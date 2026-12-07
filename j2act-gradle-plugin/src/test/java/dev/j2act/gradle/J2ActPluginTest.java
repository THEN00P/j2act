package dev.j2act.gradle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * What id("io.github.then00p.j2act") sets up (ADR 0025), checked without running npm: tasks, defaults that
 * the build script overrides, and the Eclipse files Buildship does not write itself.
 * j2act-processor comes from the local repository (./mvnw install).
 */
class J2ActPluginTest {

  @TempDir Path project;

  static Stream<String> gradleVersions() {
    return Stream.of(System.getProperty("gradle.versions", "9.8.0").split(","));
  }

  private void write(String path, String text) throws IOException {
    Path file = project.resolve(path);
    Files.createDirectories(file.getParent());
    Files.write(file, text.getBytes(StandardCharsets.UTF_8));
  }

  private String read(String path) throws IOException {
    return new String(Files.readAllBytes(project.resolve(path)), StandardCharsets.UTF_8);
  }

  private void setUp(String packageJson, String extraBuild) throws IOException {
    write("settings.gradle", "rootProject.name = 'demo'\n");
    write("build.gradle", "plugins {\n  id 'war'\n  id 'io.github.then00p.j2act'\n}\n"
      + "repositories {\n  mavenLocal()\n  mavenCentral()\n}\n" + extraBuild);
    if (packageJson != null) {
      write("package.json", packageJson);
      write("tsconfig.json", "{}");
    }
    write("src/main/java/demo/Hello.java", "package demo;\n\npublic class Hello {\n}\n");
    write("src/main/java/demo/Hello.client.js", "export const hello = {};\n");
  }

  private BuildResult run(String gradle, String... tasks) {
    return GradleRunner.create()
      .withProjectDir(project.toFile())
      .withPluginClasspath()
      .withGradleVersion(gradle)
      .withArguments(tasks)
      .build();
  }

  private static final String SHOW = "tasks.register('show') {\n"
    + "  def bundle = tasks.named('j2actBundle')\n"
    + "  def nodeVersion = node.version\n"
    + "  def download = node.download\n"
    + "  doLast {\n"
    + "    println 'bundle=' + bundle.get().class.name\n"
    + "    println 'node=' + nodeVersion.get() + ' download=' + download.get()\n"
    + "  }\n"
    + "}\n";

  @ParameterizedTest @MethodSource("gradleVersions")
  void aPackageJsonBringsTheViteTasksWithDefaultsTheBuildScriptOverrides(String gradle) throws IOException {
    setUp("{\"name\":\"demo\",\"packageManager\":\"pnpm@10.32.1\"}",
      SHOW + "node {\n  version = '22.12.0'\n  download = false\n}\n");
    String output = run(gradle, "tasks", "--all", "show").getOutput();
    for (String task : new String[] {"j2actBundle", "j2actTypecheck", "explodedWar", "j2actEclipseApt"}) {
      assertTrue(output.contains(task), task + " missing: " + output);
    }
    assertTrue(output.contains("bundle=com.github.gradle.node.pnpm.task.PnpmTask"), "packageManager picks pnpm: " + output);
    assertTrue(output.contains("node=22.12.0 download=false"), "node { } wins over the plugin's conventions: " + output);
  }

  @ParameterizedTest @MethodSource("gradleVersions")
  void withoutAPackageJsonThereIsNoViteAndNoNode(String gradle) throws IOException {
    setUp(null, "");
    String output = run(gradle, "tasks", "--all").getOutput();
    assertFalse(output.contains("j2actBundle"), output);
    assertFalse(output.contains("nodeSetup"), output);
    assertTrue(output.contains("explodedWar"), output);
  }

  @ParameterizedTest @MethodSource("gradleVersions")
  void plainClientModulesBesideTheJavaSourcesAreResources(String gradle) throws IOException {
    setUp(null, "");
    run(gradle, "processResources");
    assertTrue(Files.isRegularFile(project.resolve("build/resources/main/demo/Hello.client.js")));
  }

  /**
   * Every task the plugin adds or configures serializes into the configuration cache, and the
   * entry is reused. A dry run, so no npm: the cache holds the task graph either way.
   */
  @ParameterizedTest @MethodSource("gradleVersions")
  void theConfigurationCacheStoresAndReusesTheBuild(String gradle) throws IOException {
    setUp("{\"name\":\"demo\"}", "");
    String[] tasks = {"--configuration-cache", "--dry-run", "build", "explodedWar", "j2actEclipseApt"};
    String first = run(gradle, tasks).getOutput();
    assertTrue(first.contains("Configuration cache entry stored"), first);
    assertTrue(first.contains(":j2actBundle SKIPPED") && first.contains(":j2actTypecheck SKIPPED"), first);
    String second = run(gradle, tasks).getOutput();
    assertTrue(second.contains("Configuration cache entry reused"), second);
  }

  @ParameterizedTest @MethodSource("gradleVersions")
  void eclipseGetsAnnotationProcessingAndAWtpDeploymentThatCarriesItsOutputs(String gradle) throws IOException {
    setUp("{\"name\":\"demo\"}", "");
    run(gradle, "j2actEclipseApt", "eclipseWtp");
    assertTrue(read(".factorypath").contains("j2act-processor"), read(".factorypath"));
    String apt = read(".settings/org.eclipse.jdt.apt.core.prefs");
    assertTrue(apt.contains("org.eclipse.jdt.apt.aptEnabled=true"), apt);
    assertTrue(apt.contains("org.eclipse.jdt.apt.genSrcDir=bin/generated-sources/annotations"), "project-relative: " + apt);
    String jdt = read(".settings/org.eclipse.jdt.core.prefs");
    assertTrue(jdt.contains("org.eclipse.jdt.core.compiler.processAnnotations=enabled"), jdt);
    assertTrue(jdt.contains("*.ts"), "TypeScript is not copied as a resource: " + jdt);
    String component = read(".settings/org.eclipse.wst.common.component");
    for (String folder : new String[] {"bin/main", "bin/default", "build/j2act"}) {
      assertTrue(component.contains("source-path=\"" + folder + "\""), folder + " not published: " + component);
    }
    assertTrue(read(".settings/org.eclipse.wst.common.project.facet.core.xml").contains("facet=\"jst.web\" version=\"6.0\""));
  }

  /**
   * ADR 0036: the jar packages enhanced classes, while the class folders, which run, tests and IDEs use, stay plain.
   * j2act-core and j2act-html come from the local repository at the plugin's version.
   */
  @ParameterizedTest @MethodSource("gradleVersions")
  void theJarCarriesEnhancedClassesAndTheClassFoldersStayPlain(String gradle) throws IOException {
    write("settings.gradle", "rootProject.name = 'demo'\n");
    write("build.gradle", "plugins {\n  id 'io.github.then00p.j2act'\n}\n"
      + "repositories {\n  mavenLocal()\n  mavenCentral()\n}\n"
      + "dependencies {\n  implementation 'io.github.then00p.j2act:j2act-html:" + J2ActPlugin.VERSION + "'\n}\n");
    write("src/main/java/demo/Home.java", "package demo;\n\n"
      + "import static j2act.Reactive.*;\nimport static j2act.html.TagCreator.*;\n\n"
      + "public class Home extends j2act.LiveComponent<Home> {\n"
      + "  @Override protected j2act.View setup() {\n"
      + "    var name = createSignal(\"Ada\");\n"
      + "    return () -> div(p(\"hello \" + name.get()), button(\"x\").onClick(e -> name.set(\"Grace\")));\n"
      + "  }\n}\n");
    String output = run(gradle, "--configuration-cache", "jar").getOutput();
    assertTrue(output.contains("j2act: 1 of 1 classes enhanced"), output);
    String plain = new String(Files.readAllBytes(project.resolve("build/classes/java/main/demo/Home.class")),
      StandardCharsets.ISO_8859_1);
    assertFalse(plain.contains("j2act$enhanced"), "the class folder stays plain");
    try (java.util.zip.ZipFile jar = new java.util.zip.ZipFile(project.resolve("build/libs/demo.jar").toFile())) {
      java.util.zip.ZipEntry entry = jar.getEntry("demo/Home.class");
      String packaged = new String(jar.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1);
      assertTrue(packaged.contains("j2act$enhanced"), "the jar's class is enhanced");
      assertTrue(packaged.contains("j2act/internal/regions/Regions"), "and has regions");
    }
    assertTrue(run(gradle, "--configuration-cache", "jar").getOutput().contains("Configuration cache entry reused"));
  }

  /** ADR 0036: j2act.enhance.classFolders enhances the class folder itself, and keeps it enhanced across builds. */
  @ParameterizedTest @MethodSource("gradleVersions")
  void classFoldersAreEnhancedOnlyWhenAsked(String gradle) throws IOException {
    theJarCarriesEnhancedClassesAndTheClassFoldersStayPlain(gradle);
    String output = run(gradle, "--configuration-cache", "-Pj2act.enhance.classFolders=true", "classes").getOutput();
    assertTrue(output.contains("j2act: 1 of 1 classes enhanced"), output);
    String enhanced = new String(Files.readAllBytes(project.resolve("build/classes/java/main/demo/Home.class")),
      StandardCharsets.ISO_8859_1);
    assertTrue(enhanced.contains("j2act$enhanced"), "the class folder is enhanced");
    assertTrue(run(gradle, "--configuration-cache", "-Pj2act.enhance.classFolders=true", "classes").getOutput()
      .contains("Configuration cache entry reused"));
    // Without the flag the compile's input changed: it runs again, and its output is plain.
    run(gradle, "classes");
    String plain = new String(Files.readAllBytes(project.resolve("build/classes/java/main/demo/Home.class")),
      StandardCharsets.ISO_8859_1);
    assertFalse(plain.contains("j2act$enhanced"), "plain again without the flag");
    // Skip is an input of the compile too: turning it on, and off again, compiles the class folder again.
    run(gradle, "-Pj2act.enhance.classFolders=true", "classes");
    run(gradle, "-Pj2act.enhance.classFolders=true", "-Pj2act.enhance.skip=true", "classes");
    String skipped = new String(Files.readAllBytes(project.resolve("build/classes/java/main/demo/Home.class")),
      StandardCharsets.ISO_8859_1);
    assertFalse(skipped.contains("j2act$enhanced"), "plain with skip");
    run(gradle, "-Pj2act.enhance.classFolders=true", "classes");
    String again = new String(Files.readAllBytes(project.resolve("build/classes/java/main/demo/Home.class")),
      StandardCharsets.ISO_8859_1);
    assertTrue(again.contains("j2act$enhanced"), "enhanced again without skip");
  }

  /** The same setting kept in the build script: j2act { enhance { classFolders = true } }. */
  @ParameterizedTest @MethodSource("gradleVersions")
  void theBuildScriptKeepsTheSetting(String gradle) throws IOException {
    theJarCarriesEnhancedClassesAndTheClassFoldersStayPlain(gradle);
    Files.write(project.resolve("build.gradle"), "\nj2act {\n  enhance {\n    classFolders = true\n  }\n}\n"
      .getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
    run(gradle, "--configuration-cache", "classes");
    String enhanced = new String(Files.readAllBytes(project.resolve("build/classes/java/main/demo/Home.class")),
      StandardCharsets.ISO_8859_1);
    assertTrue(enhanced.contains("j2act$enhanced"), "the class folder is enhanced");
  }

  /** ADR 0035, 0036: a bean is made to track its reads, unless its package is excluded in the build script. */
  @ParameterizedTest @MethodSource("gradleVersions")
  void beansTrackTheirReadsUnlessTheirPackageIsExcluded(String gradle) throws IOException {
    theJarCarriesEnhancedClassesAndTheClassFoldersStayPlain(gradle);
    write("src/main/java/demo/Bean.java", "package demo;\n\npublic class Bean {\n  private String name;\n"
      + "  public String getName() {\n    return name;\n  }\n}\n");
    String output = run(gradle, "--configuration-cache", "jar").getOutput();
    assertTrue(output.contains("1 store classes tracked"), output);
    Files.write(project.resolve("build.gradle"), "\nj2act {\n  enhance {\n    trackExcludes = ['demo.']\n  }\n}\n"
      .getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
    output = run(gradle, "--configuration-cache", "jar").getOutput();
    assertTrue(output.contains("j2act: ") && !output.contains("store classes tracked"), output);
  }

  /**
   * ADR 0036: a bean extending a dependency's class is tracked only while that class has no fields, private ones
   * included, which the task's classpath has to see change.
   */
  @ParameterizedTest @MethodSource("gradleVersions")
  void aPrivateFieldInADependencysSuperclassStopsTracking(String gradle) throws Exception {
    theJarCarriesEnhancedClassesAndTheClassFoldersStayPlain(gradle);
    Files.write(project.resolve("build.gradle"), "\ndependencies {\n  implementation files('libs/base.jar')\n}\n"
      .getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
    baseJar("public int y() {\n    return 0;\n  }");
    write("src/main/java/demo/Bean.java", "package demo;\n\npublic class Bean extends base.Base {\n  private String name;\n"
      + "  public String getName() {\n    return name;\n  }\n}\n");
    String output = run(gradle, "jar").getOutput();
    assertTrue(output.contains("1 store classes tracked"), output);
    baseJar("private int y;\n  public int y() {\n    return y;\n  }");
    output = run(gradle, "jar").getOutput();
    assertTrue(output.contains("j2act: ") && !output.contains("store classes tracked"), output);
  }

  /** libs/base.jar, holding base.Base with this body. */
  private void baseJar(String body) throws Exception {
    Path src = project.resolve("base-src/base/Base.java");
    Files.createDirectories(src.getParent());
    Files.write(src, ("package base;\n\npublic class Base {\n  " + body + "\n}\n").getBytes(StandardCharsets.UTF_8));
    Path classes = project.resolve("base-classes");
    javax.tools.JavaCompiler javac = javax.tools.ToolProvider.getSystemJavaCompiler();
    assertTrue(javac.run(null, null, null, "--release", "11", "-d", classes.toString(), src.toString()) == 0);
    Path jar = project.resolve("libs/base.jar");
    Files.createDirectories(jar.getParent());
    try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
      out.putNextEntry(new java.util.jar.JarEntry("base/Base.class"));
      out.write(Files.readAllBytes(classes.resolve("base/Base.class")));
      out.closeEntry();
    }
  }
}
