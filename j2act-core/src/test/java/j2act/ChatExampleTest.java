package j2act;

import static j2act.Reactive.auth;
import static j2act.Reactive.createSignal;
import static j2act.Reactive.createStore;
import static j2act.Reactive.useSharedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import j2act.internal.json.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * ADR 0037: a chat page written the way apps write one. Shared stores are looked up by key, a user's and a chat's.
 * Writes come from a store's own methods and from helpers that compose them with other work, as persisting to a
 * database. Rights are checked in the view, deciding whether a button renders, and inside a handler, deciding what it
 * does. Messages are a list kept by id.
 */
class ChatExampleTest {

  public static class Message {
    private long id;
    private String sender;
    private String text;

    Message() {
    }

    Message(long id, String sender, String text) {
      this.id = id;
      this.sender = sender;
      this.text = text;
    }

    public long getId() {
      return id;
    }

    public String getSender() {
      return sender;
    }

    public String getText() {
      return text;
    }
  }

  /** A user, shared by key: their name and whether they are an admin. */
  @SharedScoped
  public static class ChatUser extends Store {
    final Signal<String> name = createSignal(String.valueOf(sharedKey()));
    final Signal<Boolean> admin = createSignal(false);
  }

  /** A chat, shared by key. Its own methods change only it. */
  @SharedScoped
  public static class Chat extends Store {
    final Signal<String> owner = createSignal("ada");
    final Stored<List<Message>> messages = createStore(new ArrayList<>());
    final Signal<Long> highlighted = createSignal(0L);
    final Signal<Boolean> deleted = createSignal(false);

    void delete() {
      deleted.set(true);
    }

    void highlightMessage(long id) {
      highlighted.set(id);
    }
  }

  /** What the app's "database" got: written by a helper, beside the shared store. */
  static final List<String> SAVED = new CopyOnWriteArrayList<>();

  /** Business logic composed outside the stores, as apps write it: it reads and writes them like any other code. */
  static final class ChatHelper {
    static boolean isOwner(Chat chat, ChatUser user) {
      return chat.owner.get().equals(user.name.get());
    }

    static void deleteMessage(Chat chat, Message message) {
      chat.messages.update(list -> list.removeIf(m -> m.getId() == message.getId()));
    }

    static Message appendMessageAndPersist(Chat chat, ChatUser user, String text) {
      long id = chat.messages.get().stream().mapToLong(Message::getId).max().orElse(0) + 1;
      Message message = new Message(id, user.name.get(), text);
      SAVED.add(text);
      chat.messages.update(list -> list.add(message));
      return message;
    }
  }

  static final class ChatPage extends LiveComponent<ChatPage> {
    @Override protected View setup() {
      ChatUser user = useSharedStore(ChatUser.class, auth().name());
      Chat chat = useSharedStore(Chat.class, "myChat");
      var draft = createSignal("");
      return () -> T.page(
        "chat",
        T.div(
          ChatHelper.isOwner(chat, user)
            ? T.button("Delete Chat")
              .onClick(e -> chat.delete())
            : null,
          T.div(
            KeyedListTest.keyed(chat.messages.get(), Message::getId, message -> T.div(
              T.span(message.getText()),
              message.getSender().equals(user.name.get())
                ? T.button("delete " + message.getId())
                  .onClick(e -> ChatHelper.deleteMessage(chat, message))
                : null
            ))
          )
            .withId("messages"),
          T.input()
            .withId("draft")
            .onChange(e -> draft.set(e.value())),
          T.button("Send")
            .onClick(e -> {
              Message appended = ChatHelper.appendMessageAndPersist(chat, user, draft.get());
              if (user.admin.get()) {
                chat.highlightMessage(appended.getId());
              }
              draft.set("");
            }),
          T.span("highlighted:" + chat.highlighted.get() + ";deleted:" + chat.deleted.get() + ";")
        )
      );
    }
  }

  private static BrowserStoreTest.Page open(Harness h, String user) {
    return new BrowserStoreTest.Page(h.engine, "/", BrowserStoreTest.withCookieAs(null, user)).connect();
  }

  private static void type(BrowserStoreTest.Page page, String text) {
    int from = page.conn.size();
    page.engine.onMessage(page.conn, Json.object("type", "event", "id", "d" + text.hashCode(), "handler",
      Harness.handlerOn(page.html, "change", "draft"), "value", text));
    page.conn.await(from, m -> "ack".equals(m.get("type")));
  }

  private static void click(BrowserStoreTest.Page page, String label) {
    int from = page.conn.size();
    String id = "c" + label.hashCode() + from;
    page.engine.onMessage(page.conn, Json.object("type", "event", "id", id, "handler",
      Harness.clickOn(everything(page), label), "value", ""));
    page.conn.await(from, m -> "ack".equals(m.get("type")) && id.equals(m.get("id")));
  }

  /** The page as it is now: the last patch of its whole body, or the served page. */
  private static String now(BrowserStoreTest.Page page, String wanted) {
    Harness.eventually(() -> page.conn.since(0, m -> m.toString().contains(wanted)).size() > 0, wanted);
    return wanted;
  }

  @Test
  void theOwnerSeesDeleteChatAndOthersDoNot() {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      assertTrue(open(h, "ada").html.contains("Delete Chat"));
      assertFalse(open(h, "bob").html.contains("Delete Chat"));
    }
  }

  @Test
  void aHelperAppendsAndPersistsAndEachUserGetsButtonsForTheirOwnMessages() {
    SAVED.clear();
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page ada = open(h, "ada");
      BrowserStoreTest.Page bob = open(h, "bob");
      type(ada, "hello");
      click(ada, "Send");
      now(bob, "<span>hello</span>");
      type(bob, "hi ada");
      click(bob, "Send");
      now(ada, "<span>hi ada</span>");
      assertEquals(List.of("hello", "hi ada"), SAVED);
      Chat chat = h.engine.sharedStore(Chat.class, "myChat");
      assertEquals(2, chat.messages.get().size());
      // Bob deletes his own message through the helper; Ada has no button for it.
      Harness.eventually(() -> bob.conn.since(0, m -> m.toString().contains("delete 2")).size() > 0, "bob's button");
      click(bob, "delete 2");
      Harness.eventually(() -> chat.messages.get().size() == 1, "bob's message went");
      assertFalse(everything(ada).contains("delete 2"), "ada never had a button for bob's message");
    }
  }

  @Test
  void anAdminsSendHighlightsTheirMessageAndAnotherUsersDoesNot() {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      h.engine.sharedStore(ChatUser.class, "ada").admin.set(true);
      BrowserStoreTest.Page ada = open(h, "ada");
      type(ada, "pinned");
      click(ada, "Send");
      now(ada, "highlighted:1;");
      BrowserStoreTest.Page bob = open(h, "bob");
      type(bob, "plain");
      click(bob, "Send");
      Chat chat = h.engine.sharedStore(Chat.class, "myChat");
      Harness.eventually(() -> chat.messages.get().size() == 2, "bob's message landed");
      assertEquals(1L, chat.highlighted.get().longValue(), "bob is no admin: his send highlights nothing");
    }
  }

  @Test
  void theOwnerDeletesTheChatThroughItsOwnMethod() {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page ada = open(h, "ada");
      click(ada, "Delete Chat");
      now(ada, "deleted:true;");
    }
  }

  /** The served page and every message since, newest first: where a button that came later finds its id. */
  private static String everything(BrowserStoreTest.Page page) {
    List<java.util.Map<String, String>> messages = page.conn.since(0, m -> true);
    StringBuilder out = new StringBuilder();
    for (int i = messages.size() - 1; i >= 0; i--) {
      out.append(messages.get(i).values()).append('\n');
    }
    return out.append(page.html).toString().replace("\\\"", "\"");
  }
}
