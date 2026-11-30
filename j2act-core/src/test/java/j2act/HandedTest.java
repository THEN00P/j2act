package j2act;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import j2act.internal.json.Json;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ADR 0037: what moves with a store goes as one message. Every field of SharedHub.Handed, each set to a value of its
 * own, comes back the same from the message as the server taking the store reads it: a field added without going into
 * the message fails here, not in review.
 */
class HandedTest {

  @Test
  void everythingAStoreHasArrivesWhereItMoves() throws Exception {
    List<Field> fields = new ArrayList<>();
    for (Field f : SharedHub.Handed.class.getDeclaredFields()) {
      if (!Modifier.isStatic(f.getModifiers())) {
        f.setAccessible(true);
        fields.add(f);
      }
    }
    Constructor<?> make = SharedHub.Handed.class.getDeclaredConstructors()[0];
    assertEquals(fields.size(), make.getParameterCount(), "the constructor sets every field");
    Object[] args = new Object[fields.size()];
    for (int i = 0; i < args.length; i++) {
      args[i] = sample(make.getParameterTypes()[i], i);
    }
    SharedHub.Handed sent = (SharedHub.Handed) make.newInstance(args);
    SharedHub.Handed got = arrive(sent);
    for (int i = 0; i < fields.size(); i++) {
      Field f = fields.get(i);
      assertEquals(args[i], f.get(sent), f.getName() + " is set by the constructor's argument " + i);
      Object back = f.get(got);
      if (back instanceof Map) {
        back = new LinkedHashMap<>((Map<?, ?>) back);
      }
      assertEquals(args[i], back, f.getName() + " arrives as it went");
    }
  }

  /** A batch that failed goes with its error, one that landed with none, in the order they were applied. */
  @Test
  void eachBatchGoesWithHowItWent() {
    Map<String, String> applied = new LinkedHashMap<>();
    applied.put("a:1", null);
    applied.put("a:2", "this write fails on purpose");
    applied.put("a:3", null);
    SharedHub.Handed got = arrive(new SharedHub.Handed("T", null, null, null, null, null, "g", 0, Map.of(), Map.of(),
      applied));
    assertEquals(new ArrayList<>(applied.entrySet()), new ArrayList<>(got.applied.entrySet()));
    assertTrue(got.applied.containsKey("a:1") && got.applied.get("a:1") == null);
  }

  /** Through JSON text, as the link sends it, and read back as the server taking it does. */
  @SuppressWarnings("unchecked")
  private static SharedHub.Handed arrive(SharedHub.Handed sent) {
    StringBuilder text = new StringBuilder();
    Json.write(sent.wire(), text);
    return SharedHub.Handed.read((Map<String, Object>) Json.parse(text.toString()));
  }

  private static Object sample(Class<?> type, int i) {
    if (type == String.class) {
      return "value " + i;
    }
    if (type == long.class) {
      return 1000L + i;
    }
    if (type == Map.class) {
      Map<String, String> m = new LinkedHashMap<>();
      m.put("first " + i, "one " + i);
      m.put("second " + i, "two " + i);
      return m;
    }
    return fail("HandedTest has no sample for a " + type + ": add one, and make sure the message carries it");
  }
}
