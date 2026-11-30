package j2act.internal.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import j2act.internal.json.Json;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * ADR 0037: a path to a part of a store names a list's element by its id, and still names it after the wire, where
 * JSON gives back an int id as a Long and a UUID as a string.
 */
class PathsTest {

  public static class Message {
    private int id;
    private boolean allowed;

    Message() {
    }

    Message(int id, boolean allowed) {
      this.id = id;
      this.allowed = allowed;
    }
  }

  public static class Note {
    private UUID id;
    private String text;

    Note() {
    }

    Note(UUID id, String text) {
      this.id = id;
      this.text = text;
    }
  }

  /** The steps as another server gets them: each key wired, written as JSON, read and unwired. */
  @SuppressWarnings("unchecked")
  private static Object[] overTheWire(Object[] steps, int count) {
    List<Object> wired = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      wired.add(Paths.wire(steps[i]));
    }
    StringBuilder json = new StringBuilder();
    Json.write(wired, json);
    List<Object> back = (List<Object>) Json.parse(json.toString());
    Object[] out = new Object[back.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = Paths.unwire(back.get(i));
    }
    return out;
  }

  @Test
  void aRowWithAnIntIdIsFoundAfterTheWire() {
    List<Message> before = Arrays.asList(new Message(1, true), new Message(2, false));
    Object[] steps = Paths.steps(before, new Object[] {0, "allowed"});
    assertEquals(true, steps[2]);
    Object[] there = overTheWire(steps, 2);
    assertEquals(true, Paths.at(before, there, 2), "the row is found by its id");
    List<Message> after = Arrays.asList(new Message(1, false), new Message(2, false));
    Object now = Paths.at(after, there, 2);
    assertEquals(false, now);
    assertFalse(Paths.same(steps[2], now), "what was seen changed");
  }

  @Test
  void aRowWithAUuidIdIsFoundAfterTheWire() {
    UUID id = UUID.randomUUID();
    List<Note> notes = Arrays.asList(new Note(UUID.randomUUID(), "a"), new Note(id, "b"));
    Object[] steps = Paths.steps(notes, new Object[] {1, "text"});
    assertEquals("b", Paths.at(notes, overTheWire(steps, 2), 2));
  }

  /** A map's null key is a key like any other, not the mark of a read of the whole map. */
  @Test
  void aMapsNullKeyIsAKey() {
    Map<String, String> map = new java.util.LinkedHashMap<>();
    map.put(null, "x");
    map.put("a", "y");
    Object[] steps = Paths.steps(map, new Object[] {null});
    assertEquals("x", steps[steps.length - 1]);
    Object[] there = overTheWire(steps, 1);
    map.remove(null);
    assertEquals(Paths.MISSING, Paths.at(map, there, 1), "the key went");
    Object[] whole = Paths.steps(map, new Object[] {Paths.WHOLE});
    assertEquals(map, whole[whole.length - 1], "the whole map");
    assertEquals(Paths.WHOLE, Paths.unwire(Paths.wire(Paths.WHOLE)));
  }

  @Test
  void aMapsIntegerKeyAndASetsMemberAreFoundAfterTheWire() {
    Map<Integer, Boolean> allowed = new java.util.HashMap<>();
    allowed.put(7, true);
    Object[] steps = Paths.steps(allowed, new Object[] {7});
    Object[] there = overTheWire(steps, 1);
    assertEquals(true, Paths.at(allowed, there, 1), "the entry is found by its key");
    allowed.put(7, false);
    assertEquals(false, Paths.at(allowed, there, 1), "and its change shows");
    java.util.Set<Integer> members = new java.util.HashSet<>(Arrays.asList(3));
    Object[] member = overTheWire(Paths.steps(members, new Object[] {3}), 1);
    assertEquals(true, Paths.at(members, member, 1));
    members.remove(3);
    assertEquals(Paths.MISSING, Paths.at(members, member, 1), "a member that went is not there, as a map's key");
  }

  @Test
  void scalarsThatCameOverTheWireCompareAsTheirKind() {
    assertTrue(Paths.same(5, 5L));
    assertTrue(Paths.same(1.5f, 1.5d));
    assertFalse(Paths.same(5, 6L));
    assertFalse(Paths.same("5", 5L));
  }
}
