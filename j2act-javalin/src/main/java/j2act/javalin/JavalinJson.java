package j2act.javalin;

import java.lang.reflect.Type;

import io.javalin.json.JavalinJackson;
import io.javalin.json.JsonMapper;

import j2act.JsonBinding;

/**
 * The app's Javalin JSON mapper for client module values (ADR 0022), so they serialize as its endpoints' do. Javalin's
 * mappers write a String as JSON that is already written; a value is not, so strings and nulls go through j2act's own
 * binding.
 */
final class JavalinJson implements JsonBinding {

  private final JsonMapper mapper;

  private JavalinJson(JsonMapper mapper) {
    this.mapper = mapper;
  }

  /** The app's mapper; null for Javalin's default when Jackson is not on the classpath, which then cannot work. */
  static JsonBinding of(kotlin.Lazy<? extends JsonMapper> configured) {
    JsonMapper mapper;
    try {
      mapper = configured.getValue();
    } catch (RuntimeException | LinkageError e) {
      return null;
    }
    if (mapper instanceof JavalinJackson && !present("com.fasterxml.jackson.databind.ObjectMapper")) {
      return null;
    }
    return new JavalinJson(mapper);
  }

  private static boolean present(String name) {
    try {
      Class.forName(name, false, JavalinJson.class.getClassLoader());
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  @Override public String write(Object value) {
    if (value == null || value instanceof String) {
      return JsonBinding.basic().write(value);
    }
    return mapper.toJsonString(value, value.getClass());
  }

  @Override public Object read(String json, Type type) {
    return mapper.fromJsonString(json, type);
  }
}
