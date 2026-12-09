package j2act.processor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;

/**
 * The checks of ADR 0008, run on Nodes so javac and ECJ agree by construction. Trees
 * are not attributed when processors run, so names are resolved here from the imports
 * and javax.lang.model, which both compilers implement fully. Anything that does not
 * resolve is left alone: a check can miss, but it never guesses.
 */
final class Checks {

  private static final String TAG_HELPERS = "j2act.html.TagHelpers";
  private static final String TAG_CREATOR = "j2act.html.TagCreator";
  private static final String COMPONENT = "j2act.ComponentTag";
  private static final String LIVE_COMPONENT = "j2act.LiveComponent";
  private static final String LAYOUT = "j2act.Layout";
  private static final String REACTIVE = "j2act.Reactive";
  private static final String UNSAFE_HTML = "j2act.UnsafeHtml";
  private static final String ALLOW_UNSAFE = "j2act.AllowUnsafe";
  private static final String PRIMITIVE = "j2act.Primitive";
  private static final String STORED = "j2act.Stored";
  private static final String STORE = "j2act.Store";
  private static final String STREAM = "java.util.stream.Stream";

  private static final Set<String> ROUTE_READS = new HashSet<>(Arrays.asList("pathParam", "queryParam", "auth"));

  /** What differs between the readers of a shared store, which its code cannot use (ADR 0037). */
  private static final Set<String> READER_READS = new HashSet<>(Arrays.asList("auth", "pathParam", "queryParam",
    "useTab", "useTabStore", "useBrowser", "useBrowserStore", "navigate", "liveWhileHidden"));
  private static final String SHARED_SCOPED = "j2act.SharedScoped";

  /** Setters of URL-valued attributes in the generated tags. */
  private static final Set<String> URL_SETTERS = new HashSet<>(Arrays.asList(
    "withHref", "withSrc", "withAction", "withFormaction", "withPoster", "withCite", "withData",
    "withPing", "withBackground", "withCodebase", "withManifest"));
  private static final Set<String> URL_ATTRIBUTES = new HashSet<>(Arrays.asList(
    "href", "src", "action", "formaction", "poster", "cite", "data", "ping", "background", "codebase",
    "manifest", "xlink:href"));

  private final Elements elements;
  private final Types types;
  private final Source source;

  Checks(ProcessingEnvironment env, Source source) {
    this.elements = env.getElementUtils();
    this.types = env.getTypeUtils();
    this.source = source;
  }

  /** Checks a type from source and the types nested in it. */
  /**
   * A type as written in this type's source, with each name resolved as javac would, to binary names:
   * List<Todo> becomes java.util.List<com.example.Todo>. Null when a name does not resolve.
   */
  String resolveGeneric(TypeElement context, String written) {
    Scope scope = new Scope(context, source.imports(context));
    StringBuilder out = new StringBuilder();
    StringBuilder name = new StringBuilder();
    for (int i = 0; i <= written.length(); i++) {
      char c = i < written.length() ? written.charAt(i) : '\0';
      if (c == '<' || c == '>' || c == ',' || c == '[' || c == ']' || c == '\0') {
        if (name.length() > 0) {
          String n = name.toString();
          if (n.equals("?")) {
            out.append("java.lang.Object");
          } else if (javax.lang.model.SourceVersion.isKeyword(n)) {
            out.append(n);
          } else {
            TypeElement resolved = scope.typeNamed(n);
            if (resolved == null) {
              return null;
            }
            out.append(elements.getBinaryName(resolved));
          }
          name.setLength(0);
        }
        if (c != '\0') {
          out.append(c);
        }
      } else if (!Character.isWhitespace(c)) {
        name.append(c);
      }
    }
    return out.toString();
  }

  void check(TypeElement type) {
    Scope scope = new Scope(type, source.imports(type));
    componentSelfType(type, scope);
    boolean typeAllowsUnsafe = allowsUnsafe(type);
    boolean shared = isSharedStore(type);
    for (Element member : type.getEnclosedElements()) {
      if (member.getKind() == ElementKind.FIELD) {
        if (shared) {
          sharedValueType((VariableElement) member, scope);
        }
        Node node = source.member(member);
        if (node != null && callsRetainedState(node, scope)) {
          scope.retainedFields.add(member.getSimpleName().toString());
          retainedType((VariableElement) member, scope);
        }
      }
    }
    for (Element member : type.getEnclosedElements()) {
      ElementKind kind = member.getKind();
      if (kind.isClass() || kind.isInterface()) {
        check((TypeElement) member);
      } else if (kind == ElementKind.METHOD || kind == ElementKind.CONSTRUCTOR || kind == ElementKind.FIELD
          || kind == ElementKind.ENUM_CONSTANT) {
        Node node = source.member(member);
        if (node != null) {
          if (kind == ElementKind.METHOD) {
            scope.methods.add(node);
            if (scope.isType(type, COMPONENT)) {
              componentMethod(member, node, scope);
            }
          } else if (kind == ElementKind.CONSTRUCTOR && scope.isType(type, COMPONENT)
              && !scope.isType(type, LIVE_COMPONENT) && !scope.isType(type, LAYOUT)) {
            plainFieldFromConstructor((ExecutableElement) member, node, scope);
          }
          retainedOnOneLine(node, scope);
          scan(node, scope, typeAllowsUnsafe || allowsUnsafe(member));
        }
      }
    }
    for (Node block : source.initializers(type)) {
      scan(block, scope, typeAllowsUnsafe);
    }
  }

  /**
   * A component passes its own class to ComponentTag, as a tag does to Tag: withKey(...) returns that type, so a chain
   * goes on with the component's own builders. A class it is not compiles and fails at run time, where the chain casts
   * this component to it, and so does a class that passes its type parameter on but can be made: new Base<Other>().
   * A subclass of a component inherits its argument, which it is. No class there gives withKey(...) back as a plain
   * ComponentTag, which ends the chain. Local classes, which the processor does not see, fail when made.
   */
  private void componentSelfType(TypeElement type, Scope scope) {
    if (type.getKind() != ElementKind.CLASS || !scope.isType(type, COMPONENT)
        || type.getQualifiedName().contentEquals(COMPONENT)) {
      return;
    }
    TypeMirror argument = null;
    boolean raw = false;
    for (TypeMirror t = type.asType(); t != null; ) {
      TypeMirror next = null;
      for (TypeMirror parent : types.directSupertypes(t)) {
        Element element = types.asElement(parent);
        if (element == null || element.getKind() != ElementKind.CLASS) {
          continue;
        }
        if (((TypeElement) element).getQualifiedName().contentEquals(COMPONENT)) {
          List<? extends TypeMirror> arguments = ((DeclaredType) parent).getTypeArguments();
          raw = arguments.isEmpty();
          argument = raw ? null : arguments.get(0);
        } else {
          next = parent;
        }
      }
      if (argument != null || raw) {
        break;
      }
      t = next;
    }
    String name = type.getSimpleName().toString();
    if (argument != null && argument.getKind() == TypeKind.TYPEVAR) {
      // An abstract base passes its own parameter on; the class that fixes it is checked in turn.
      if (!type.getModifiers().contains(javax.lang.model.element.Modifier.ABSTRACT)) {
        source.report(Diagnostic.Kind.ERROR, "j2act: " + name + " passes its type parameter on to ComponentTag but"
          + " can be made, so new " + name + "<Other>() would be cast to Other after withKey(...); make it abstract and"
          + " give each component a class of its own", type);
      }
      return;
    }
    if (raw) {
      source.report(Diagnostic.Kind.WARNING, "j2act: " + name + " extends a component class without a type argument,"
        + " so withKey(...) returns a plain ComponentTag and ends a chain of its builders; pass the class itself, as in"
        + " extends ComponentTag<" + name + ">", type);
    } else if (argument != null && !fitsSelf(type, argument)) {
      source.report(Diagnostic.Kind.ERROR, "j2act: " + name + " passes " + argument + " as its own type, so a chain"
        + " after withKey(...) casts it to that class and fails at run time; pass " + name + " itself", type);
    }
  }

  /**
   * Whether a component is the class it passes, and passes its own class with its own type parameters: Row<T> passing
   * Row<T>, not Row<String>. Compared class first, then argument by argument, since javac and ECJ do not agree on
   * isSubtype for a member of a generic class (Outer<P>.Inner).
   */
  private boolean fitsSelf(TypeElement type, TypeMirror argument) {
    Element named = types.asElement(argument);
    if (!(named instanceof TypeElement)
        || !types.isSubtype(types.erasure(type.asType()), types.erasure(argument))) {
      return false;
    }
    if (!named.equals(type)) {
      // A subclass of a component inherits its argument, which it is.
      return true;
    }
    List<? extends TypeMirror> arguments = ((DeclaredType) argument).getTypeArguments();
    List<? extends javax.lang.model.element.TypeParameterElement> parameters = type.getTypeParameters();
    if (arguments.isEmpty()) {
      return true;
    }
    for (int i = 0; i < parameters.size(); i++) {
      if (i >= arguments.size() || !types.isSameType(arguments.get(i), parameters.get(i).asType())) {
        return false;
      }
    }
    return true;
  }

  private void scan(Node node, Scope scope, boolean allowsUnsafe) {
    if (node.kind == Node.Kind.CALL) {
      if (!allowsUnsafe) {
        unsafeCall(node, scope);
      }
      missingKeys(node, scope);
      nesting(node, scope);
      retainedChangedInPlace(node, scope);
      readsInAsync(node, scope);
      transactionalSelfCall(node, scope);
      partGetters(node, scope);
      readerReadInShared(node, scope);
      effectTrackingNothing(node, scope);
    } else if (node.kind == Node.Kind.REF) {
      transactionalSelfCall(node, scope);
    } else if (node.kind == Node.Kind.NEW && !allowsUnsafe && scope.isType(scope.typeNamed(node.type), UNSAFE_HTML)) {
      report(node, scope, "new UnsafeHtml() renders raw HTML; sanitize the input and mark the method "
        + "@AllowUnsafe(\"why it is safe\") (ADR 0008)");
    }
    for (Node child : node.children) {
      scan(child, scope, allowsUnsafe);
    }
  }

  // ---- unsafeHtml and script URLs (ADR 0008)

  private void unsafeCall(Node call, Scope scope) {
    if (call.name.equals("unsafeHtml") && scope.isOwnedBy(scope.candidates(call), TAG_HELPERS)) {
      report(call, scope, "unsafeHtml() renders raw HTML; sanitize the input and mark the method "
        + "@AllowUnsafe(\"why it is safe\") (ADR 0008)");
    } else if (URL_SETTERS.contains(call.name) && call.args.size() == 1) {
      scriptUrl(call.args.get(0), call.name + "()", scope);
    } else if (call.name.equals("attr") && call.args.size() == 2 && call.args.get(0).kind == Node.Kind.STRING
        && URL_ATTRIBUTES.contains(call.args.get(0).value.toLowerCase(Locale.ROOT))) {
      scriptUrl(call.args.get(1), "attr(\"" + call.args.get(0).value + "\")", scope);
    }
  }

  private void scriptUrl(Node value, String where, Scope scope) {
    String url = prefix(value);
    if (url == null) {
      return;
    }
    // Browsers drop tabs and newlines anywhere in a URL and leading spaces and controls.
    StringBuilder normalized = new StringBuilder();
    for (char c : url.toCharArray()) {
      if (c != '\t' && c != '\n' && c != '\r' && (normalized.length() > 0 || c > ' ')) {
        normalized.append(Character.toLowerCase(c));
      }
    }
    String scheme = normalized.toString();
    Node literal = leading(value);
    if (scheme.startsWith("javascript:") || scheme.startsWith("vbscript:")) {
      report(literal, scope, scheme.substring(0, scheme.indexOf(':') + 1) + " URL in " + where
        + " runs script; use an event handler, or mark the method @AllowUnsafe(\"why it is safe\") (ADR 0008)");
    } else if (scheme.startsWith("data:") && !scheme.matches("data:(image|audio|video|font)/.*")) {
      report(literal, scope, "data: URL in " + where + " can carry a script document; "
        + "mark the method @AllowUnsafe(\"why it is safe\") if it is trusted (ADR 0008)");
    }
  }

  /** The literal text a string expression starts with; adjacent literals fold, as ECJ's parser does. */
  private static String prefix(Node node) {
    if (node.kind == Node.Kind.STRING) {
      return node.value;
    }
    if (node.kind == Node.Kind.CONCAT && node.children.size() == 2) {
      String left = prefix(node.children.get(0));
      if (left == null || !isConstant(node.children.get(0))) {
        return left;
      }
      String right = prefix(node.children.get(1));
      return right == null ? left : left + right;
    }
    return null;
  }

  private static boolean isConstant(Node node) {
    return node.kind == Node.Kind.STRING
      || node.kind == Node.Kind.CONCAT && node.children.size() == 2
        && isConstant(node.children.get(0)) && isConstant(node.children.get(1));
  }

  private static Node leading(Node node) {
    return node.kind == Node.Kind.CONCAT ? leading(node.children.get(0)) : node;
  }

  // ---- captured locals in query loaders (ADR 0020)

  // ---- setup once (ADR 0031)

  private void componentMethod(Element method, Node node, Scope scope) {
    String name = method.getSimpleName().toString();
    if (name.length() > 4 && name.startsWith("with") && Character.isUpperCase(name.charAt(4))) {
      plainFieldInSetter(method, node, scope);
    } else if (name.equals("setup")) {
      readOnceInSetup(node, scope);
      catchAllInView(method, node, scope);
    }
    boundaryArguments(node, scope);
  }

  /** A description is dropped after its Props are taken, so a plain field written by with* is lost. */
  private void plainFieldInSetter(Element method, Node node, Scope scope) {
    for (Node assign : descendants(node, Node.Kind.ASSIGN)) {
      Node target = assign.children.isEmpty() ? null : assign.children.get(0);
      String field = null;
      if (target != null && target.kind == Node.Kind.IDENT && local(target, target.name) == null) {
        field = target.name;
      } else if (target != null && target.kind == Node.Kind.SELECT && target.receiver != null
          && target.receiver.is(Node.Kind.IDENT, "this")) {
        field = target.name;
      }
      if (field != null) {
        source.report(Diagnostic.Kind.ERROR, "j2act: " + method.getSimpleName() + " writes plain field " + field
          + ", which is lost: a parent's render only hands over Props, so make it a Prop (ADR 0031)", method);
        return;
      }
    }
  }

  /**
   * A component's slot keeps its first instance, and a parent's later render only hands over Props (ADR 0031), so a
   * plain field set from a constructor argument keeps the first value given. Pages and layouts are made by the router,
   * never described by a parent, so theirs are fine.
   */
  private void plainFieldFromConstructor(ExecutableElement constructor, Node node, Scope scope) {
    java.util.Set<String> parameters = new java.util.HashSet<>();
    for (VariableElement parameter : constructor.getParameters()) {
      parameters.add(parameter.getSimpleName().toString());
    }
    if (parameters.isEmpty()) {
      return;
    }
    for (Node assign : descendants(node, Node.Kind.ASSIGN)) {
      if (assign.children.size() < 2) {
        continue;
      }
      Node target = assign.children.get(0);
      String field = null;
      if (target.kind == Node.Kind.SELECT && target.receiver != null && target.receiver.is(Node.Kind.IDENT, "this")) {
        field = target.name;
      } else if (target.kind == Node.Kind.IDENT && !parameters.contains(target.name) && local(target, target.name) == null) {
        field = target.name;
      }
      if (field == null || isPrimitiveField(constructor, field, scope)) {
        continue; // this.label = prop(label): a Prop's value crosses (ADR 0031)
      }
      Node value = assign.children.get(1);
      boolean fromArgument = value.kind == Node.Kind.IDENT && parameters.contains(value.name);
      for (Node read : descendants(value, Node.Kind.IDENT)) {
        fromArgument |= parameters.contains(read.name);
      }
      if (fromArgument) {
        source.report(Diagnostic.Kind.WARNING, "j2act: the constructor sets plain field " + field + " from its arguments,"
          + " which only the first render sees: the slot keeps its first instance and a parent's later render hands over"
          + " only Props, so make it a Prop with a with* setter (ADR 0031)", constructor);
        return;
      }
    }
  }

  private static boolean isPrimitiveField(ExecutableElement constructor, String name, Scope scope) {
    for (Element member : constructor.getEnclosingElement().getEnclosedElements()) {
      if (member.getKind() == ElementKind.FIELD && member.getSimpleName().contentEquals(name)) {
        Element type = member.asType().getKind() == javax.lang.model.type.TypeKind.DECLARED
          ? ((javax.lang.model.type.DeclaredType) member.asType()).asElement() : null;
        return type instanceof TypeElement && scope.isType((TypeElement) type, PRIMITIVE);
      }
    }
    return false;
  }

  /** A read directly in setup, outside any lambda, happens once and never updates. */
  private void readOnceInSetup(Node node, Scope scope) {
    for (Node child : node.children) {
      if (child.kind == Node.Kind.LAMBDA || child.kind == Node.Kind.CLASS) {
        continue;
      }
      if (isPrimitiveRead(child, scope)) {
        report(child, scope, child.receiver.name + " is read once during setup and never updates; read it inside a "
          + "lambda, or say it is meant with untrack(...) (ADR 0031)");
      }
      readOnceInSetup(child, scope);
    }
  }

  /** at(...) reads the property off a method reference, and anything else names none (ADR 0035). */
  private void partGetters(Node call, Scope scope) {
    if (!call.name.equals("at") || call.receiver == null || call.receiver.kind != Node.Kind.IDENT || call.args.isEmpty()
        || !scope.isType(scope.typeOf(call.receiver), STORED)) {
      return;
    }
    for (Node arg : call.args) {
      if (arg.kind != Node.Kind.REF) {
        report(arg, scope, "at(...) takes a reference to a public getter, such as User::getName: this names no property"
          + " and fails when it runs (ADR 0035)");
      }
    }
  }

  /** async(...) runs off the lane, where nothing follows a read: as in Solid, reads go before it (ADR 0033). */
  private void readsInAsync(Node call, Scope scope) {
    if (!call.name.equals("async") || call.args.size() != 1 || call.args.get(0).kind != Node.Kind.LAMBDA
        || !scope.isOwnedBy(scope.candidates(call), REACTIVE)) {
      return;
    }
    for (Node read : descendants(call.args.get(0), Node.Kind.CALL)) {
      if (isPrimitiveRead(read, scope)) {
        report(read, scope, read.receiver.name + " is read inside async(...), off the lane, where nothing follows it: "
          + "read it in the memo before async(...), or say it is meant with untrack(...) (ADR 0033)");
      } else if (ROUTE_READS.contains(read.name) && read.receiver == null
          && scope.isOwnedBy(scope.candidates(read), REACTIVE)) {
        report(read, scope, read.name + "() is read inside async(...), off the lane, where nothing follows it: "
          + "read it in the memo before async(...) (ADR 0033)");
      }
    }
  }

  private boolean isPrimitiveRead(Node node, Scope scope) {
    return node.is(Node.Kind.CALL, "get") && node.args.isEmpty() && node.receiver != null
      && node.receiver.kind == Node.Kind.IDENT && scope.isType(scope.typeOf(node.receiver), PRIMITIVE);
  }

  /** Reading a value not loaded yet throws an Error that stops rendering, which these would catch. */
  private void catchAllInView(Element method, Node node, Scope scope) {
    for (Node lambda : descendants(node, Node.Kind.LAMBDA)) {
      for (Node variable : descendants(lambda, Node.Kind.VAR)) {
        if (variable.body == null && ("Throwable".equals(variable.type) || "Error".equals(variable.type)
            || "java.lang.Throwable".equals(variable.type) || "java.lang.Error".equals(variable.type))) {
          source.report(Diagnostic.Kind.WARNING, "j2act: catch (" + variable.type + " " + variable.name
            + ") in a view also catches what stops rendering at loading(...); catch Exception (ADR 0031)", method);
          return;
        }
      }
    }
  }

  /** Java evaluates arguments before the call, so a read here happens before the boundary exists. */
  private void boundaryArguments(Node node, Scope scope) {
    for (Node call : descendants(node, Node.Kind.CALL)) {
      if ((call.name.equals("loading") || call.name.equals("errored")) && scope.isOwnedBy(scope.candidates(call), REACTIVE)) {
        for (Node argument : call.args) {
          if (argument.kind != Node.Kind.LAMBDA) {
            directRead(argument, call, scope);
          }
        }
      }
    }
  }

  private void directRead(Node at, Node boundary, Scope scope) {
    if (at.kind == Node.Kind.LAMBDA || at.kind == Node.Kind.CLASS) {
      return;
    }
    if (isPrimitiveRead(at, scope)) {
      report(at, scope, at.receiver.name + " is read before " + boundary.name + "(...) exists, since Java evaluates "
        + "arguments first; pass a lambda: " + boundary.name + "(() -> ...) (ADR 0031)");
    }
    for (Node child : at.children) {
      directRead(child, boundary, scope);
    }
  }

  /** The name table identifies a call by its line, so two on one line have no name to go by. */
  private void retainedOnOneLine(Node node, Scope scope) {
    Set<Integer> lines = new HashSet<>();
    for (Node call : descendants(node, Node.Kind.CALL)) {
      if (isRetainedState(call, scope) && !lines.add(source.line(call, scope.type))) {
        report(call, scope, "two createRetained calls on one line have no variable name to tell them apart; "
          + "put them on lines of their own (ADR 0031)");
      }
    }
  }

  // ---- components repeated without keys (ADR 0019)

  private void missingKeys(Node call, Scope scope) {
    if (call.args.isEmpty() || call.args.get(call.args.size() - 1).kind != Node.Kind.LAMBDA) {
      return;
    }
    String where;
    if (call.name.equals("each") && scope.isOwnedBy(scope.candidates(call), TAG_HELPERS)) {
      if (call.args.size() == 3) {
        return; // each(items, key, row): every row is keyed by its item's key.
      }
      where = "each()";
    } else if (call.name.equals("map") && call.receiver != null && call.args.size() == 1
        && scope.isType(scope.typeOf(call.receiver), STREAM)) {
      where = "Stream.map()";
    } else {
      return;
    }
    for (Node row : results(call.args.get(call.args.size() - 1))) {
      Node root = row;
      while (root.kind == Node.Kind.CALL && root.receiver != null
          && (root.receiver.kind == Node.Kind.CALL || root.receiver.kind == Node.Kind.NEW)) {
        root = root.receiver;
      }
      if ((root.kind != Node.Kind.CALL && root.kind != Node.Kind.NEW) || !scope.isType(scope.typeOf(root), COMPONENT)) {
        continue;
      }
      boolean keyed = false;
      for (Node link = row; ; link = link.receiver) {
        keyed |= link.is(Node.Kind.CALL, "withKey");
        if (link == root) {
          break;
        }
      }
      if (!keyed) {
        report(root, scope, "component in " + where + " has no withKey(...), so its state follows the row's "
          + "position instead of its item (ADR 0019)");
      }
    }
  }

  // ---- markup the parser builds otherwise (ADR 0036)

  /** Tag calls already looked at from an outer one, which saw what is open around them. */
  private final Set<Node> nested = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

  /**
   * A tag given to another where the browser's parser builds something else (j2act.internal.html.Nesting, the table
   * the renderer goes by): a div in a p, whose p the parser ends first, a tr straight in a table, which it puts into a
   * tbody of its own, text or a span fostered out of a row. The page then holds other elements than the HTML j2act
   * sends, patches are parsed into that shape again, and what the enhancer cuts out there stays part of the view
   * around it. Looked at from the outermost tag call down, so what is open includes every tag call around it.
   */
  private void nesting(Node call, Scope scope) {
    if (nested.contains(call)) {
      return;
    }
    Node root = chainRoot(call);
    if (call.kind != Node.Kind.CALL || (call != root && !call.name.equals("with")) || !isTag(root, scope)) {
      return;
    }
    if (root.name.equals("html")) {
      page(call, scope);
      return;
    }
    nesting(call, j2act.internal.html.Nesting.Open.push(null, root.name), scope);
  }

  /**
   * An html(...) a view starts with is a page's, and the renderer places what it holds itself (ADR 0007): it takes
   * the head out into the head it writes, renders the rest after it with nothing open around it, and cuts nothing
   * there. So each child is looked at as the renderer has it, as a root of its own, and the parser's rules for the
   * html element itself, which would only say how it fills in a head or a body, are not asked. But for the rows of an
   * each(...), which stand between markers of their own: what is not a body starts one, which its end marker goes into
   * and its start marker does not. A helper's html(...) counts as a page's too, as a helper building the whole page
   * is the common case; one placed inside an element is not told apart.
   */
  private void page(Node call, Scope scope) {
    Node root = chainRoot(call);
    for (Node c = call; c != null && c.kind == Node.Kind.CALL; c = c.receiver) {
      if (c == root || c.name.equals("with")) {
        nested.add(c);
        for (Node arg : c.args) {
          List<Node> tags = tags(arg, scope);
          if (arg.is(Node.Kind.CALL, "each")) {
            for (Node tag : tags) {
              if (!chainRoot(tag).name.equals("body")) {
                report(arg, scope, "each(...) in html(...): the browser's parser puts its rows into a body it makes and"
                  + " the markers around each row apart, so their patches fail; put them in body(...) (ADR 0036)");
                break;
              }
            }
          }
          for (Node tag : tags) {
            chain(tag, j2act.internal.html.Nesting.Open.push(null, chainRoot(tag).name), scope);
          }
        }
      }
      if (c == root) {
        break;
      }
    }
  }

  /** The tag calls an argument puts there: itself, or the rows an each(...) of it returns. */
  private List<Node> tags(Node arg, Scope scope) {
    List<Node> tags = new ArrayList<>();
    if (isTag(chainRoot(arg), scope)) {
      tags.add(arg);
    } else if (arg.is(Node.Kind.CALL, "each") && arg.receiver == null && !arg.args.isEmpty()
        && arg.args.get(arg.args.size() - 1).kind == Node.Kind.LAMBDA
        && scope.isOwnedBy(scope.candidates(arg), TAG_HELPERS)) {
      for (Node row : results(arg.args.get(arg.args.size() - 1))) {
        if (isTag(chainRoot(row), scope)) {
          tags.add(row);
        }
      }
    }
    return tags;
  }

  /** A tag call and the with(...) calls chained on it, whose arguments all go inside it. */
  private void chain(Node tag, j2act.internal.html.Nesting.Open inside, Scope scope) {
    for (Node c = tag; c != null && c.kind == Node.Kind.CALL; c = c.receiver) {
      if (c == chainRoot(tag) || c.name.equals("with")) {
        nesting(c, inside, scope);
      }
      if (c == chainRoot(tag)) {
        break;
      }
    }
  }

  private void nesting(Node call, j2act.internal.html.Nesting.Open open, Scope scope) {
    nested.add(call);
    if (open.name.equals("template") || j2act.internal.html.Nesting.TEXT.contains(open.name)) {
      // A template's content is parsed on its own, and text is text: nothing below is looked at alone either.
      quiet(call);
      return;
    }
    for (Node arg : call.args) {
      List<Node> tags = tags(arg, scope);
      boolean reported = false;
      for (Node tag : tags) {
        String name = chainRoot(tag).name;
        j2act.internal.html.Nesting.Fix fix = j2act.internal.html.Nesting.repair(name, open);
        if (fix != null && !reported) {
          report(arg, scope, nestingMessage(name, open, fix));
          reported = true;
        }
        j2act.internal.html.Nesting.Open inside = fix == null ? j2act.internal.html.Nesting.Open.push(open, name)
          : fix.repair == j2act.internal.html.Nesting.Repair.CLOSES
            ? j2act.internal.html.Nesting.Open.push(fix.at.up, name)
          : fix.repair == j2act.internal.html.Nesting.Repair.WRAPS ? j2act.internal.html.Nesting.Open.push(open, name)
          : open;
        chain(tag, inside, scope);
      }
    }
  }

  private void quiet(Node node) {
    for (Node child : node.children) {
      if (child.kind == Node.Kind.CALL) {
        nested.add(child);
      }
      quiet(child);
    }
  }

  private static String nestingMessage(String name, j2act.internal.html.Nesting.Open open,
      j2act.internal.html.Nesting.Fix fix) {
    if (name.equals("tr") && open.name.equals("table") && fix.repair == j2act.internal.html.Nesting.Repair.WRAPS) {
      return "tr in table(...) without tbody(...): the browser moves it into a tbody of its own, so its rows re-render"
        + " with the whole table; wrap them in tbody(...) (ADR 0036)";
    }
    String what;
    switch (fix.repair) {
      case CLOSES:
        what = "ends the " + fix.at.name + " before it";
        break;
      case WRAPS:
        what = "puts it into a " + fix.into + " of its own";
        break;
      case FOSTERS:
        what = "moves it out of the table, before it";
        break;
      case EMPTIES:
        what = "leaves it empty, and moves what is in it out";
        break;
      default:
        what = "drops its tag, keeping what is in it";
    }
    return name + " in " + open.name + "(...): the browser's parser " + what + ", so the page holds other elements than"
      + " the view, and what is cut out there re-renders with what is around it (ADR 0036)";
  }

  /** A call of one of TagCreator's tag factories. */
  private boolean isTag(Node node, Scope scope) {
    return node.kind == Node.Kind.CALL && node.receiver == null && isTagCreator(node, scope);
  }


  private boolean isTagCreator(Node call, Scope scope) {
    return scope.isOwnedBy(scope.candidates(call), TAG_CREATOR);
  }

  /** The call a chain such as tr(...).withClass(...) starts with. */
  private static Node chainRoot(Node node) {
    while (node.kind == Node.Kind.CALL && node.receiver != null && node.receiver.kind == Node.Kind.CALL) {
      node = node.receiver;
    }
    return node;
  }

  // ---- an effect that tracks nothing (ADR 0031)

  /**
   * createEffect(() -> 0, ...) runs its second half once, when the page is live: the constant stands in for a
   * dependency, and nothing says what it means. A listener kept as a value is createFrom, and a one-off onSettled.
   */
  private void effectTrackingNothing(Node call, Scope scope) {
    if (!call.name.equals("createEffect") || call.args.size() != 2 || call.args.get(0).kind != Node.Kind.LAMBDA
        || !constant(call.args.get(0).body) || !scope.isOwnedBy(scope.candidates(call), REACTIVE)) {
      return;
    }
    // A store has no moment its data is on screen, so onSettled is a component's alone.
    report(call.args.get(0), scope, "createEffect's first lambda reads nothing reactive, so the effect runs once, when"
      + " the page is live: keep a listener's latest value with createFrom(source::listen, initial), which subscribes"
      + " then and stops with its owner" + (scope.isType(scope.type, COMPONENT) ? ", or run something once with"
      + " onSettled(...)" : "") + " (ADR 0031)");
  }

  /** A literal, or a block that only returns one. */
  private static boolean constant(Node body) {
    if (body == null) {
      return false;
    }
    if (body.kind == Node.Kind.LITERAL || body.kind == Node.Kind.STRING) {
      return true;
    }
    if (body.kind == Node.Kind.OTHER && body.children.size() == 1 && body.children.get(0).kind == Node.Kind.RETURN) {
      Node returned = body.children.get(0);
      return returned.children.size() == 1 && constant(returned.children.get(0));
    }
    return false;
  }

  // ---- what a shared store's code cannot read (ADR 0037)

  /**
   * A @SharedScoped store's code runs once for every reader of the store, so a call that answers for one reader,
   * such as auth() or pathParam(), has no single answer there. The runtime refuses it too; this says so at compile time.
   */
  private void readerReadInShared(Node call, Scope scope) {
    if (!READER_READS.contains(call.name) || !isSharedStore(scope.type)) {
      return;
    }
    boolean reactive = call.receiver == null || call.receiver.is(Node.Kind.IDENT, "Reactive")
      || call.receiver.is(Node.Kind.IDENT, REACTIVE);
    if (!reactive || !scope.isOwnedBy(scope.candidates(call), REACTIVE)) {
      return;
    }
    source.report(Diagnostic.Kind.ERROR, "j2act: " + call.name + "() differs between the readers of a @SharedScoped"
      + " store, whose code runs once for all of them, so " + scope.type.getSimpleName() + " cannot use it (ADR 0037)",
      call, scope.type);
  }

  /** The type or a superclass is @SharedScoped, which is inherited. */
  private boolean isSharedStore(TypeElement type) {
    for (TypeElement t = type; t != null; ) {
      for (AnnotationMirror annotation : t.getAnnotationMirrors()) {
        if (((TypeElement) annotation.getAnnotationType().asElement()).getQualifiedName().contentEquals(SHARED_SCOPED)) {
          return true;
        }
      }
      TypeMirror parent = t.getSuperclass();
      t = parent instanceof DeclaredType ? (TypeElement) ((DeclaredType) parent).asElement() : null;
    }
    return false;
  }

  // ---- transactions skipped by self-calls (ADR 0030)

  /** Annotations a container applies through its proxy, which a call from inside the class bypasses. */
  private static final List<String> TRANSACTIONAL = Arrays.asList(
    "jakarta.transaction.Transactional", "org.springframework.transaction.annotation.Transactional",
    "jakarta.ejb.TransactionAttribute");

  /**
   * A store or component calling its own transactional method calls the object, not the
   * container's proxy, so no transaction starts: on Spring in proxy mode, and on Weld too.
   */
  private void transactionalSelfCall(Node call, Scope scope) {
    boolean viaSuper = call.receiver != null && call.receiver.is(Node.Kind.IDENT, "super");
    boolean self = call.receiver == null ? call.kind == Node.Kind.CALL : viaSuper || call.receiver.is(Node.Kind.IDENT, "this");
    if (!self || !scope.isType(scope.type, COMPONENT) && !scope.isType(scope.type, STORE)) {
      return;
    }
    // super.save() and super::save skip the proxy as this.save() does, and name the superclass's method.
    List<ExecutableElement> methods = viaSuper ? scope.superMethods(call.name) : scope.ownMethods(call.name);
    if (call.kind == Node.Kind.REF) {
      // A method reference's overload depends on its target type: only report what every overload shares.
      for (ExecutableElement method : methods) {
        if (!isTransactional(method)) {
          return;
        }
      }
    }
    List<ExecutableElement> selected = call.kind == Node.Kind.REF ? methods : selectedOverloads(methods, call, scope);
    if (selected.isEmpty()) {
      return;
    }
    for (ExecutableElement method : selected) {
      if (!isTransactional(method)) {
        return; // the call may select a plain overload: report only what is certain
      }
    }
    source.report(Diagnostic.Kind.ERROR, "j2act: " + call.name + "() is transactional, but a call from inside "
      + scope.type.getSimpleName() + " skips the container's proxy, so no transaction starts; call it through the"
      + " bean injected into itself (@Inject " + scope.type.getSimpleName() + " self) or move it to a service"
      + " (ADR 0030)", call.kind == Node.Kind.REF ? call.receiver : call, scope.type);
  }

  /**
   * The overloads a call can select: those its argument count fits, narrowed by the argument types
   * when every one is plain to see. Unknown types keep every overload of the right arity.
   */
  private List<ExecutableElement> selectedOverloads(List<ExecutableElement> methods, Node call, Scope scope) {
    List<ExecutableElement> fits = new ArrayList<>();
    for (ExecutableElement method : methods) {
      if (accepts(method, call.args.size())) {
        fits.add(method);
      }
    }
    if (fits.size() < 2) {
      return fits;
    }
    List<TypeMirror> arguments = new ArrayList<>();
    for (Node argument : call.args) {
      TypeMirror type = scope.mirrorOf(argument);
      if (type == null) {
        return fits;
      }
      arguments.add(types.erasure(type));
    }
    // Java's phases (JLS 15.12.2): fixed arity without boxing, then fixed arity with boxing (a
    // varargs parameter taken as its array type in both), then varargs expansion.
    for (int phase = 1; phase <= 3; phase++) {
      List<ExecutableElement> applicable = new ArrayList<>();
      for (ExecutableElement method : fits) {
        boolean candidate = phase < 3 ? method.getParameters().size() == arguments.size() : method.isVarArgs();
        if (candidate && argumentsFit(method, arguments, phase == 3, phase > 1)) {
          applicable.add(method);
        }
      }
      if (!applicable.isEmpty()) {
        return mostSpecific(applicable, phase == 3 ? arguments.size() : -1);
      }
    }
    return new ArrayList<>();
  }

  /**
   * The one overload Java selects among applicable ones, the one whose parameters all fit the
   * others' (JLS 15.12.2.5); all of them when none is more specific than the rest. In the varargs
   * phase, signatures are compared expanded to the call's argument count.
   */
  private List<ExecutableElement> mostSpecific(List<ExecutableElement> applicable, int expandTo) {
    if (expandTo >= 0) {
      // One comparison length for every candidate: the call's arguments or the longest declaration.
      for (ExecutableElement method : applicable) {
        expandTo = Math.max(expandTo, method.getParameters().size());
      }
    }
    for (ExecutableElement candidate : applicable) {
      boolean specific = true;
      for (ExecutableElement other : applicable) {
        if (other != candidate && !parametersFit(signature(candidate, expandTo), signature(other, expandTo))) {
          specific = false;
          break;
        }
      }
      if (specific) {
        return java.util.Collections.singletonList(candidate);
      }
    }
    return applicable;
  }

  /** A method's parameter types, or with expandTo set, expanded to that many with the varargs element type. */
  private List<TypeMirror> signature(ExecutableElement method, int expandTo) {
    List<TypeMirror> out = new ArrayList<>();
    List<? extends VariableElement> parameters = method.getParameters();
    if (expandTo < 0 || !method.isVarArgs()) {
      for (VariableElement parameter : parameters) {
        out.add(types.erasure(parameter.asType()));
      }
      return out;
    }
    // At least one varargs element, so save() still compares String... with Object... (JLS 15.12.2.5).
    for (int i = 0; i < Math.max(expandTo, parameters.size()); i++) {
      TypeMirror type = parameters.get(Math.min(i, parameters.size() - 1)).asType();
      if (i >= parameters.size() - 1 && type.getKind() == TypeKind.ARRAY) {
        type = ((javax.lang.model.type.ArrayType) type).getComponentType();
      }
      out.add(types.erasure(type));
    }
    return out;
  }

  /** Whether every type of a is assignable to the matching type of b. */
  private boolean parametersFit(List<TypeMirror> a, List<TypeMirror> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i++) {
      if (!types.isAssignable(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether the arguments fit the parameters: the last one expanded to its element type when expand
   * is set, and boxing or unboxing allowed only when loose is.
   */
  private boolean argumentsFit(ExecutableElement method, List<TypeMirror> arguments, boolean expand, boolean loose) {
    List<? extends VariableElement> parameters = method.getParameters();
    for (int i = 0; i < arguments.size(); i++) {
      TypeMirror parameter = parameters.get(Math.min(i, parameters.size() - 1)).asType();
      if (expand && i >= parameters.size() - 1 && parameter.getKind() == TypeKind.ARRAY) {
        parameter = ((javax.lang.model.type.ArrayType) parameter).getComponentType();
      }
      TypeMirror target = types.erasure(parameter);
      if (!loose && arguments.get(i).getKind().isPrimitive() != target.getKind().isPrimitive()) {
        return false; // strict invocation: no boxing or unboxing
      }
      if (!types.isAssignable(arguments.get(i), target)) {
        return false;
      }
    }
    return true;
  }

  /** Whether a call with this many arguments can select the method. */
  private static boolean accepts(ExecutableElement method, int arguments) {
    int parameters = method.getParameters().size();
    return method.isVarArgs() ? arguments >= parameters - 1 : arguments == parameters;
  }

  private static boolean isTransactional(ExecutableElement method) {
    if (method.getModifiers().contains(javax.lang.model.element.Modifier.PRIVATE)
        || method.getModifiers().contains(javax.lang.model.element.Modifier.STATIC)) {
      return false;
    }
    return annotatedWith(method, TRANSACTIONAL) || annotatedWith(method.getEnclosingElement(), TRANSACTIONAL);
  }

  private static boolean annotatedWith(Element element, List<String> names) {
    for (AnnotationMirror annotation : element.getAnnotationMirrors()) {
      if (names.contains(((TypeElement) annotation.getAnnotationType().asElement()).getQualifiedName().toString())) {
        return true;
      }
    }
    return false;
  }

  // ---- Retained State (ADR 0026)

  /** Calls on a value that change it in place, so a retained State never sees a write. */
  private static final Set<String> MUTATORS = new HashSet<>(Arrays.asList(
    "add", "addAll", "addFirst", "addLast", "remove", "removeAll", "removeIf", "retainAll", "clear", "put",
    "putAll", "putIfAbsent", "replace", "replaceAll", "compute", "computeIfAbsent", "computeIfPresent", "merge",
    "sort", "push", "pop", "offer", "poll"));

  /** Values a snapshot can never hold: they are code, handles or open resources, not data. */
  private static final List<String> NOT_RETAINABLE = Arrays.asList(
    "java.util.stream.BaseStream", "java.io.InputStream", "java.io.OutputStream", "java.io.Reader",
    "java.io.Writer", "java.nio.channels.Channel", "java.sql.Connection", "java.lang.Thread",
    "java.util.concurrent.Future", "jakarta.persistence.EntityManager", "j2act.Primitive", "j2act.Store",
    "j2act.ComponentTag", "j2act.UploadRef", "j2act.Exchange");

  private boolean isRetainedState(Node node, Scope scope) {
    return node.kind == Node.Kind.CALL && node.name.equals("createRetained") && scope.isOwnedBy(scope.candidates(node), REACTIVE);
  }

  /** A field initializer that is, or chains from, createRetained(...). */
  private boolean callsRetainedState(Node member, Scope scope) {
    for (Node node : member.children) {
      for (Node link = node; link != null && link.kind == Node.Kind.CALL; link = link.receiver) {
        if (isRetainedState(link, scope)) {
          return true;
        }
      }
    }
    return false;
  }

  /** Owner.name, a field of a store initialized with createRetained(...) (ADR 0030). */
  private boolean isRetainedStoreField(TypeElement owner, String name) {
    for (Element member : owner.getEnclosedElements()) {
      if (member.getKind() == ElementKind.FIELD && member.getSimpleName().contentEquals(name)) {
        Node node = source.member(member);
        return node != null && callsRetainedState(node, new Scope(owner, source.imports(owner)));
      }
    }
    return false;
  }

  private boolean isRetainedChain(Node value, Scope scope) {
    for (Node link = value; link != null && link.kind == Node.Kind.CALL; link = link.receiver) {
      if (isRetainedState(link, scope)) {
        return true;
      }
    }
    return false;
  }

  /** name.get().add(...) or name.get().setX(...) on a retained field or store: no set(), so no save. */
  private void retainedChangedInPlace(Node call, Scope scope) {
    Node get = call.receiver;
    if (get == null || !get.is(Node.Kind.CALL, "get") || !get.args.isEmpty() || get.receiver == null) {
      return;
    }
    boolean mutator = MUTATORS.contains(call.name)
      || call.name.length() > 3 && call.name.startsWith("set") && Character.isUpperCase(call.name.charAt(3));
    if (!mutator) {
      return;
    }
    Node field = get.receiver;
    String name;
    Node local = field.kind == Node.Kind.IDENT ? local(field, field.name) : null;
    if (local != null) {
      if (local.body != null && isRetainedChain(local.body, scope)) {
        report(call, scope, "retained " + field.name + " is changed in place by " + call.name + "(), which is not saved; "
          + "set a new value with " + field.name + ".set(...) (ADR 0026)");
      }
      return;
    }
    if (field.kind == Node.Kind.IDENT) {
      name = field.name;
    } else if (field.kind == Node.Kind.SELECT && field.receiver != null && field.receiver.is(Node.Kind.IDENT, "this")) {
      name = field.name;
    } else if (field.kind == Node.Kind.SELECT && field.receiver != null) {
      TypeElement owner = scope.typeOf(field.receiver);
      if (owner != null && isRetainedStoreField(owner, field.name)) {
        report(call, scope, "retained " + field.name + " is changed in place by " + call.name + "(), which is not "
          + "saved; set a new value with " + field.name + ".set(...) (ADR 0026)");
      }
      return;
    } else {
      return;
    }
    if (scope.retainedFields.contains(name)) {
      report(call, scope, "retained " + name + " is changed in place by " + call.name + "(), which is not saved; "
        + "set a new value with " + name + ".set(...) (ADR 0026)");
    }
  }

  /** State&lt;T&gt; fields whose T is code, a handle or an open resource. */
  private void retainedType(VariableElement field, Scope scope) {
    TypeMirror declared = field.asType();
    if (!(declared instanceof DeclaredType) || ((DeclaredType) declared).getTypeArguments().size() != 1) {
      return;
    }
    TypeElement value = scope.element(((DeclaredType) declared).getTypeArguments().get(0));
    if (value == null) {
      return;
    }
    String reason = null;
    if (value.getKind() == ElementKind.INTERFACE && isFunctional(value)) {
      reason = "a function";
    } else {
      for (String name : NOT_RETAINABLE) {
        if (scope.isType(value, name)) {
          reason = "a " + value.getSimpleName();
          break;
        }
      }
    }
    if (reason != null) {
      source.report(Diagnostic.Kind.WARNING, "j2act: retained " + field.getSimpleName() + " holds " + reason
        + ", which a snapshot cannot store as JSON (ADR 0026)", field);
    }
  }

  /**
   * A value of a @SharedScoped store must be able to cross between servers as JSON one day (ADR 0037): a function, an
   * Object, an interface JSON cannot read back, or a class it cannot make, here or in what it holds, cannot. Development
   * checks it at runtime too; this says so where the store is written.
   */
  private void sharedValueType(VariableElement field, Scope scope) {
    TypeMirror declared = field.asType();
    if (!(declared instanceof DeclaredType) || field.getModifiers().contains(javax.lang.model.element.Modifier.STATIC)) {
      return;
    }
    TypeElement holder = scope.element(declared);
    List<? extends TypeMirror> args = ((DeclaredType) declared).getTypeArguments();
    if (holder == null || !scope.isType(holder, PRIMITIVE) || args.size() != 1) {
      return;
    }
    String reason = notJson(args.get(0), scope, new HashSet<>(), "");
    if (reason != null) {
      source.report(Diagnostic.Kind.WARNING, "j2act: " + field.getSimpleName() + " of a @SharedScoped store holds "
        + reason + ", which cannot cross between servers as JSON (ADR 0037)", field);
    }
  }

  private static final Set<String> COLLECTIONS = new HashSet<>(Arrays.asList("java.util.List", "java.util.Set",
    "java.util.Map", "java.util.Collection", "java.util.SortedMap", "java.util.SortedSet", "java.util.Optional"));

  /** Why a value of this type cannot cross as JSON, or null when it can or that cannot be told. */
  private String notJson(TypeMirror type, Scope scope, Set<String> seen, String path) {
    if (type.getKind().isPrimitive()) {
      return null;
    }
    if (type.getKind() == TypeKind.ARRAY) {
      return notJson(((javax.lang.model.type.ArrayType) type).getComponentType(), scope, seen, path);
    }
    if (!(type instanceof DeclaredType)) {
      // A type variable or a wildcard: what it stands for is not known here.
      return null;
    }
    TypeElement e = (TypeElement) ((DeclaredType) type).asElement();
    String name = e.getQualifiedName().toString();
    String at = path.isEmpty() ? "" : " in " + path;
    if (name.equals("java.lang.Object")) {
      return "an Object" + at + ", which JSON reads back as no type in particular";
    }
    if (e.getKind() == ElementKind.INTERFACE && isFunctional(e)) {
      return "a function" + at;
    }
    for (String not : NOT_RETAINABLE) {
      if (scope.isType(e, not)) {
        return "a " + e.getSimpleName() + at;
      }
    }
    if (COLLECTIONS.contains(name) || name.startsWith("java.util.") && scope.isType(e, "java.util.Collection")
        || name.startsWith("java.util.") && scope.isType(e, "java.util.Map")) {
      for (TypeMirror arg : ((DeclaredType) type).getTypeArguments()) {
        String reason = notJson(arg, scope, seen, path);
        if (reason != null) {
          return reason;
        }
      }
      return null;
    }
    if (name.startsWith("java.") || name.startsWith("javax.")) {
      // The JDK's values, as String, a number or a date, which JSON bindings carry.
      return null;
    }
    if (e.getKind() == ElementKind.ENUM) {
      return null;
    }
    if (e.getKind() == ElementKind.INTERFACE) {
      return "the interface " + e.getSimpleName() + at + ", which JSON cannot read back";
    }
    boolean record = e.getKind().name().equals("RECORD");
    if (!record && e.getModifiers().contains(javax.lang.model.element.Modifier.ABSTRACT)) {
      return "the abstract class " + e.getSimpleName() + at + ", which JSON cannot read back";
    }
    if (!record && !hasNoArgConstructor(e)) {
      return e.getSimpleName() + at + ", which has no constructor without arguments to read it back with";
    }
    if (!seen.add(name)) {
      return null;
    }
    for (Element member : e.getEnclosedElements()) {
      if (member.getKind() != ElementKind.FIELD
          || member.getModifiers().contains(javax.lang.model.element.Modifier.STATIC)
          || member.getModifiers().contains(javax.lang.model.element.Modifier.TRANSIENT)) {
        continue;
      }
      String reason = notJson(member.asType(), scope, seen, e.getSimpleName() + "." + member.getSimpleName());
      if (reason != null) {
        return reason;
      }
    }
    return null;
  }

  private static boolean hasNoArgConstructor(TypeElement type) {
    for (Element member : type.getEnclosedElements()) {
      if (member.getKind() == ElementKind.CONSTRUCTOR && ((ExecutableElement) member).getParameters().isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private static boolean isFunctional(TypeElement type) {
    for (AnnotationMirror annotation : type.getAnnotationMirrors()) {
      if (((TypeElement) annotation.getAnnotationType().asElement()).getQualifiedName()
          .contentEquals("java.lang.FunctionalInterface")) {
        return true;
      }
    }
    return false;
  }

  /** What a lambda returns: its expression body, or the operands of its own return statements. */
  private static List<Node> results(Node lambda) {
    List<Node> returns = new ArrayList<>();
    collectReturns(lambda.body, returns);
    if (returns.isEmpty() && lambda.body != null) {
      returns.add(lambda.body);
    }
    return returns;
  }

  private static void collectReturns(Node node, List<Node> out) {
    if (node == null || node.kind == Node.Kind.LAMBDA || node.kind == Node.Kind.CLASS) {
      return;
    }
    if (node.kind == Node.Kind.RETURN && node.body != null) {
      out.add(node.body);
    }
    for (Node child : node.children) {
      collectReturns(child, out);
    }
  }

  // ---- helpers

  private void report(Node at, Scope scope, String message) {
    source.report(Diagnostic.Kind.WARNING, "j2act: " + message, at, scope.type);
  }

  private static boolean allowsUnsafe(Element element) {
    for (Element e = element; e != null && !(e instanceof PackageElement); e = e.getEnclosingElement()) {
      for (AnnotationMirror annotation : e.getAnnotationMirrors()) {
        if (((TypeElement) annotation.getAnnotationType().asElement()).getQualifiedName().contentEquals(ALLOW_UNSAFE)) {
          return true;
        }
      }
    }
    return false;
  }

  /** The local variable or parameter a simple name refers to at this node, or null. */
  private static Node local(Node at, String name) {
    for (Node child = at, parent = at.parent; parent != null; child = parent, parent = parent.parent) {
      int index = parent.children.indexOf(child);
      for (int i = index - 1; i >= 0; i--) {
        Node sibling = parent.children.get(i);
        if (sibling.is(Node.Kind.VAR, name)) {
          return sibling;
        }
      }
    }
    return null;
  }

  private static boolean isWithin(Node node, Node ancestor) {
    for (Node n = node; n != null; n = n.parent) {
      if (n == ancestor) {
        return true;
      }
    }
    return false;
  }

  private static List<Node> descendants(Node node, Node.Kind kind) {
    List<Node> out = new ArrayList<>();
    for (Node child : node.children) {
      if (child.kind == kind) {
        out.add(child);
      }
      out.addAll(descendants(child, kind));
    }
    return out;
  }

  /** Name resolution inside one type: locals from the Node tree, everything else from the model. */
  private final class Scope {
    final TypeElement type;
    /** Fields initialized with retainedState(...) (ADR 0026). */
    final Set<String> retainedFields = new HashSet<>();
    /** The method members of this type, as opposed to fields, constructors and initializers. */
    final Set<Node> methods = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final List<Source.Import> imports;
    private final String packageName;

    Scope(TypeElement type, List<Source.Import> imports) {
      this.type = type;
      this.imports = imports;
      this.packageName = elements.getPackageOf(type).getQualifiedName().toString();
    }

    boolean isReactive(Node local) {
      TypeElement declared = local.type.equals("var") ? typeOf(local.body) : typeNamed(local.type);
      return isType(declared, PRIMITIVE) || isType(declared, STORE);
    }

    boolean isType(TypeElement candidate, String name) {
      TypeElement target = elements.getTypeElement(name);
      return candidate != null && target != null
        && types.isSubtype(types.erasure(candidate.asType()), types.erasure(target.asType()));
    }

    /** This type's own methods of that name, declared here or inherited, not those of an enclosing type. */
    List<ExecutableElement> ownMethods(String name) {
      return methods(type, name);
    }

    /**
     * The static type of an argument when it is plain to see, primitives included: literals, and
     * locals or fields declared with a primitive or a class. Null otherwise.
     */
    TypeMirror mirrorOf(Node node) {
      switch (node.kind) {
        case STRING:
        case CONCAT:
          return elements.getTypeElement("java.lang.String").asType();
        case LITERAL:
          return primitive(node.type);
        case IDENT: {
          Node local = local(node, node.name);
          if (local != null && local.type != null && !local.type.equals("var") && primitive(local.type) != null) {
            return primitive(local.type);
          }
          if (local == null && !node.name.equals("this")) {
            Element field = field(type, node.name);
            if (field != null && field.asType().getKind().isPrimitive()) {
              return field.asType();
            }
          }
          break;
        }
        default:
          break;
      }
      TypeElement declared = typeOf(node);
      return declared == null ? null : declared.asType();
    }

    private TypeMirror primitive(String keyword) {
      switch (keyword == null ? "" : keyword) {
        case "int": return types.getPrimitiveType(TypeKind.INT);
        case "long": return types.getPrimitiveType(TypeKind.LONG);
        case "float": return types.getPrimitiveType(TypeKind.FLOAT);
        case "double": return types.getPrimitiveType(TypeKind.DOUBLE);
        case "boolean": return types.getPrimitiveType(TypeKind.BOOLEAN);
        case "char": return types.getPrimitiveType(TypeKind.CHAR);
        case "byte": return types.getPrimitiveType(TypeKind.BYTE);
        case "short": return types.getPrimitiveType(TypeKind.SHORT);
        case "null": return types.getNullType();
        default: return null;
      }
    }

    /** The superclass's methods of that name, as super.name() selects them. */
    List<ExecutableElement> superMethods(String name) {
      TypeMirror superclass = type.getSuperclass();
      return superclass.getKind() == TypeKind.DECLARED ? methods((TypeElement) types.asElement(superclass), name) : new ArrayList<>();
    }

    boolean isOwnedBy(List<ExecutableElement> methods, String owner) {
      for (ExecutableElement method : methods) {
        if (((TypeElement) method.getEnclosingElement()).getQualifiedName().contentEquals(owner)) {
          return true;
        }
      }
      return false;
    }

    /** The static type of an expression when it is plain to see, else null. */
    TypeElement typeOf(Node node) {
      if (node == null) {
        return null;
      }
      switch (node.kind) {
        case NEW:
          return typeNamed(node.type);
        case CALL: {
          TypeElement common = null;
          for (ExecutableElement method : candidates(node)) {
            TypeElement returned = element(method.getReturnType());
            if (returned == null || common != null && !common.equals(returned)) {
              return null;
            }
            common = returned;
          }
          return common;
        }
        case IDENT: {
          if (node.name.equals("this")) {
            return type;
          }
          Node local = local(node, node.name);
          if (local != null) {
            return local.type.equals("var") ? typeOf(local.body) : typeNamed(local.type);
          }
          Element field = field(type, node.name);
          return field == null ? null : element(field.asType());
        }
        case SELECT: {
          if (asType(node) != null) {
            return null;
          }
          Element field = field(typeOf(node.receiver), node.name);
          return field == null ? null : element(field.asType());
        }
        default:
          return null;
      }
    }

    /** The methods a call can bind to, by name, as javac and ECJ look them up. */
    List<ExecutableElement> candidates(Node call) {
      if (call.receiver == null) {
        for (TypeElement t = type; t != null; t = enclosingType(t)) {
          List<ExecutableElement> found = methods(t, call.name);
          if (!found.isEmpty()) {
            return found;
          }
        }
        List<ExecutableElement> found = new ArrayList<>();
        for (Source.Import i : imports) {
          if (i.isStatic && !i.onDemand && i.name.endsWith("." + call.name)) {
            found.addAll(methods(elements.getTypeElement(i.name.substring(0, i.name.lastIndexOf('.'))), call.name));
          }
        }
        for (Source.Import i : imports) {
          if (found.isEmpty() && i.isStatic && i.onDemand) {
            found.addAll(methods(elements.getTypeElement(i.name), call.name));
          }
        }
        return found;
      }
      TypeElement owner = asType(call.receiver);
      return methods(owner != null ? owner : typeOf(call.receiver), call.name);
    }

    /** The type an IDENT or SELECT names, when it names a type rather than a value. */
    TypeElement asType(Node node) {
      StringBuilder dotted = new StringBuilder();
      Node first = node;
      for (; first.kind == Node.Kind.SELECT; first = first.receiver) {
        dotted.insert(0, "." + first.name);
        if (first.receiver == null) {
          return null;
        }
      }
      if (first.kind != Node.Kind.IDENT || local(first, first.name) != null || field(type, first.name) != null) {
        return null;
      }
      return typeNamed(first.name + dotted);
    }

    /** A dotted type name as written in this file. */
    TypeElement typeNamed(String name) {
      if (name == null || name.endsWith("]")) {
        return null;
      }
      int dot = name.indexOf('.');
      if (dot < 0) {
        return simple(name);
      }
      TypeElement found = simple(name.substring(0, dot));
      if (found == null) {
        return elements.getTypeElement(name);
      }
      for (String segment : name.substring(dot + 1).split("\\.")) {
        found = memberType(found, segment);
        if (found == null) {
          return null;
        }
      }
      return found;
    }

    private TypeElement simple(String name) {
      for (TypeElement t = type; t != null; t = enclosingType(t)) {
        if (t.getSimpleName().contentEquals(name)) {
          return t;
        }
        TypeElement member = memberType(t, name);
        if (member != null) {
          return member;
        }
      }
      for (Source.Import i : imports) {
        if (!i.onDemand && i.name.endsWith("." + name)) {
          TypeElement imported = elements.getTypeElement(i.name);
          if (imported != null) {
            return imported;
          }
        }
      }
      TypeElement sibling = elements.getTypeElement(packageName.isEmpty() ? name : packageName + "." + name);
      if (sibling != null) {
        return sibling;
      }
      for (Source.Import i : imports) {
        if (i.onDemand) {
          TypeElement imported = elements.getTypeElement(i.name + "." + name);
          if (imported != null) {
            return imported;
          }
        }
      }
      return elements.getTypeElement("java.lang." + name);
    }

    private TypeElement memberType(TypeElement owner, String name) {
      for (Element member : elements.getAllMembers(owner)) {
        if ((member.getKind().isClass() || member.getKind().isInterface()) && member.getSimpleName().contentEquals(name)) {
          return (TypeElement) member;
        }
      }
      return null;
    }

    private List<ExecutableElement> methods(TypeElement owner, String name) {
      List<ExecutableElement> out = new ArrayList<>();
      if (owner != null) {
        for (Element member : elements.getAllMembers(owner)) {
          if (member.getKind() == ElementKind.METHOD && member.getSimpleName().contentEquals(name)) {
            out.add((ExecutableElement) member);
          }
        }
      }
      return out;
    }

    private Element field(TypeElement owner, String name) {
      boolean outward = owner == type;
      for (TypeElement t = owner; t != null; t = outward ? enclosingType(t) : null) {
        for (Element member : elements.getAllMembers(t)) {
          if ((member.getKind() == ElementKind.FIELD || member.getKind() == ElementKind.ENUM_CONSTANT)
              && member.getSimpleName().contentEquals(name)) {
            return member;
          }
        }
      }
      return null;
    }

    private TypeElement enclosingType(TypeElement t) {
      Element outer = t.getEnclosingElement();
      return outer instanceof TypeElement ? (TypeElement) outer : null;
    }

    TypeElement element(TypeMirror type) {
      if (type.getKind() == TypeKind.TYPEVAR || type.getKind() == TypeKind.DECLARED) {
        TypeMirror erased = types.erasure(type);
        return erased instanceof DeclaredType ? (TypeElement) ((DeclaredType) erased).asElement() : null;
      }
      return null;
    }
  }
}
