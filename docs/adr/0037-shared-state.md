# Shared state across users

> Accepted. Changes ADR 0030's "Browser state" and ADR 0033's "One `Runtime` per browser" and its first rejected alternative. Replaces the "one owner per key" direction at the end of ADR 0033 and in `docs/spikes/shared-scope.md`.

A chat room, a Discord-like server with its channels, a shop's live bookkeeping: state that many people look at and change at once. Today j2act can share state between the tabs of one browser and no further. This ADR lets any page read and write state that other users' pages also read, and keeps the code the developer writes the same as for state that belongs to one page:

```java
@SharedScoped
public class ChatRoom extends Store {
  private final Signal<List<Message>> messages = createSignal(List.of());

  public List<Message> messages() { return messages.get(); }
  public void post(Message m) { messages.update(list -> plus(list, m)); }
  public void delete(Message m) { messages.update(list -> minus(list, m)); }
}

// in a page
ChatRoom room = useSharedStore(ChatRoom.class, roomId);
return () -> chat(
  room.messages().stream().map(message ->
    message(
      user.isAdmin() ? delButton(() -> room.delete(message)) : null,
      user.isMessageOwner(message) ? editButton() : null,
      message.getContent()
    )
  )
);
```

When Alice posts, `messages` changes, and every page that read it renders again with its own `user`. Alice sees an edit button on her message, an admin sees a delete button, and Bob sees the text. Nobody writes code to send anything to anyone.

## One graph per tab

Each tab has its own reactive graph and its own queue of work, as Solid has one per browser page. A shared store has a graph and a queue of its own, with no pages in it.

The reason for separate graphs is how Solid shows async work. Within one graph, a change and everything it reaches show together: a page waits until the slow loads the change set off have finished, then shows the new state in one go. With everyone in one graph, a slow load on Bob's page would hold Alice's page, and every user's rendering would run on one thread. With one graph per tab, Bob's slow load delays Bob.

## How a change reaches other pages

A shared store runs on its own lane. A write from a page does not run there at once: the writes one job of the page makes to a store, such as everything one click handler wrote, go to the store together when the job ends, in their order, and the store applies them in one job of its own. An action's writes go when its body has ended well, and not at all if it failed. `update(fn)` runs `fn` on the store's lane, on what the store has then, so a read-modify-write is atomic however many pages write at once. Code on a page that reads the store reads what the page shows, so a decision a handler makes from what it read is made on what the user saw.

When a job of the store ends, the values it changed are a new revision: a number, and the values. It publishes that revision to every graph that subscribed to one of them.

A page's first read of `room.messages()` subscribes its graph. The store answers with its current values and their revision number in one step, and sends every later revision after that, so nothing posted in between is lost. The page's graph applies each revision in one job: its own computations run, and it renders its own pages on its own queue. A revision older than what a page has changes nothing there.

The values a store publishes are immutable once published: a value as it is, and a deep store (ADR 0035) as its snapshot, which is the same object for every part that did not change. On one server, every graph reads the same objects and nothing is copied. A page keeps its own copy of a deep store's nodes, merged from each snapshot by the rows' `id` field when their class has one and by position otherwise, so what read one row runs again only when that row changed. Across servers, the same revisions travel as JSON. The developer's code is the same in both cases, and the in-process path uses the same subscription and the same revision numbers as the network, so nothing works on one server that would break on two.

A graph unsubscribes when nothing in it reads the store's value any more: a value when the engine says its mirror lost its last reader, a deep store when the last computation that read its copy ran again without reading it or ended.

## What other users see of a write

Other pages see what a store applied, never what is still on its way. A click that runs an action writing `room.messages` shows on its own page as `isPending` until the action ends, and as a guess at once if the value is optimistic (`createOptimistic`, `createOptimisticStore`), which goes when the action ends. When the body ends well, its writes go to the store, the store applies and publishes them, and the page gets that revision, the end of `isPending` and the end of the action in one change. Bob sees the message when the store has applied it, and not before.

An action that throws sends nothing, and a handler that throws sends nothing either. This differs from a Solid action, where plain writes stand when the action fails: what a page sends a store is all of the writes of the job or the action, or none of them. A body that also saves to the database ends after the save, so the store has the write only once the database does.

A click that times out may still have succeeded. A method that can be retried takes a stable id from its caller, as the spike found: a guess is matched to the real message by that id, and a retry with the same id is recognised.

A `computed` or `query` in a shared store runs once for the store, not once per reader. While a query in the store is loading, each reader sees it pending beside its old value, and only that reader's own screen waits for it, according to that reader's own boundaries. A reset at an `errored(...)` on a page loads the store's failed value again, for every reader.

## Permissions

A handler exists only for an element the page rendered (`Handlers`, ADR 0019), and a click on anything else is ignored. With every page rendered under its own user, `user.isAdmin() ? delButton() : null` is a permission check. So is a check inside the handler, `if (user.isAdmin()) chat.highlight(message)`. Apps write both, and both hold.

Rendering again later is not enough when rights change, because the change can reach the store before the page hears of it, and the click can arrive in between. So a click waits when its page is behind: when any shared value the page reads changed since the page's copy of it, by anyone but the page itself. It waits until the page has what the stores had when the click came, and has rendered that. Then it runs if its element still renders, or is refused if it does not, as a click on a button that is gone. Events after a waiting click wait behind it, in order. A check in the view decides on what is true when the click came, and so does a check in the handler, which reads the page's copy after it caught up.

Following from that:

- A click waits whenever something its page reads changed, also a message it has nothing to do with. That costs the time the page takes to apply those revisions, a few milliseconds, which it does anyway before anyone sees the click's result. The prototype (#23) waited only for the parts a handler was rendered from, which took a record of every part each render read, by every way there is to read a list, a map or a set; a read method that forgot to record let a click through on stale data. Coarser and closed is the trade.
- What changed only through this page's own earlier writes does not count: a page that has not heard back of its own last click is not behind anyone, so a quick second click on "+1" runs at once. Each published state keeps who wrote it and the few states before.
- What a permission depends on must be a tracked value: `user.isAdmin()` reads a shared store of members or roles, not a cached boolean or an untracked service call. j2act cannot tell when an untracked answer is out of date.
- A handler belongs to its target. A row rendered with a key (`withKey`, or `each(items, key, row)`) has the key in its handlers' path, so when another message is shown there, its handlers get new ids, and an old click on the delete button of message M never deletes message N that moved into its row. A row with no key keeps its position's ids, as the processor's warning about missing keys says; the check above still waits for a page whose rows moved.
- A click let through, and the writes it makes, run to their end, also an action's, whose writes go to the store when its body ends. A revocation that reached the store before the click came makes the click wait and, without its button, refuses it, or makes the handler's own check say no. A method that must not finish once rights are gone checks again itself, where the write happens; rendering promises nothing about later.
- Which stores a page may open is also decided by the page: `useSharedStore(ChatRoom.class, roomId)` is called after whatever check the page makes, and a page that never opened the room has no handlers into it.

A click's writes to several stores go to each store as a job of its own, so they do not land together (Ready for more than one server, below). The action ends once all of them have.

## Keys and lifetime

A shared store is identified by its class and a key, and the class is annotated `@SharedScoped`. The key is any value with `equals` and `hashCode` that serializes: a room id, a guild id, a shop id. `useSharedStore(Settings.class)`, with no key, is the one store of the whole application. The store reads its key with `sharedKey()`, already in its field initializers, to load what it is for. It is no container bean, since a key is no context a container knows: j2act makes it with its no-argument constructor and injects its members, as Spring's `autowireBean` and CDI's injection target do. Code outside any tab, such as a message listener, reaches it with `j2act.sharedStore(ChatRoom.class, roomId)`. Each time a store starts, it gets a new identity besides its key, so a delayed click meant for a room that ended never lands in a new room with the same key.

What looked a store up holds it: a component until it leaves the page, other code of a tab until the tab ends, a store until it ends itself. A store also lives while any graph reads one of its values. When nothing holds or reads it any more, it waits the grace window a tab has, then saves its `retainedState` as browser snapshots are (ADR 0026, 0030) and ends; that comes back when the key is looked up again. Everything else is gone: shared state is live communication between people, and the database stays where data is kept. State that must not end when nobody is looking, such as an accepted payment, belongs in the database.

A shared store's code cannot use what differs between its readers: `auth()`, `pathParam()`, `queryParam()`, `useTab()`, a tab or browser store, `navigate()`. The runtime refuses each, and the processor reports it as an error at compile time, under javac and ECJ alike.

## Browser state becomes a shared store

`@BrowserScoped` stores live on a hub keyed by the browser cookie, with ADR 0030's identity rules, as shared stores do on theirs. Tabs of one browser no longer share one graph (ADR 0033): each tab is its own graph reading the browser's stores like any other hub's. Two open tabs can show a change a moment apart when one of them waits on a slow load; in exchange, a slow load in one tab no longer holds the others, and there is one mechanism instead of two.

## Hidden pages

A page whose tab is hidden, or which lost its socket, is skipped by the graphs it reads, and gets the state each value is in once it is shown. A click on a hidden page that has to catch up gets the revisions it waits for. `liveWhileHidden()` keeps a page getting every change, for an unread count in its title.

## Security

The graph is the boundary between users. A tab's graph holds one tab under one user: its component state, tab stores and field values, including what someone typed into a password field, live there and nowhere else. A shared store's graph holds no user at all, and its code cannot read `user`, a tab store or anything else that differs between readers. So a render can only ever run as the user of the tab it belongs to, and nothing private enters a shared store unless the application's own code writes it there. This is stricter than ADR 0033's one graph per browser, where code that runs later has to say which tab it belongs to (`Tracking.in`).

Logs and errors never print a store's values, as Retained State keeps snapshots out of logs.

## Load

Separate graphs keep users apart only if their work does not compete for the same threads. The lanes have to run where the container's context is, on its executor (ADR 0017), and so does blocking work: `async(...)` bodies, action bodies and transfers. So blocking work may use only part of the executor, three quarters of a pool whose size j2act can see and 8 threads of one it cannot (`withBlockingWork`; j2act-spring takes it from Spring's task executor, no limit for one of virtual threads, and on Jakarta EE the context parameter `j2act.blockingWork` sets it), and the rest is always there for rendering and stores. Within that part each tab or store takes turns, at most four of its tasks at once (`withBlockingWorkPerTab`): one user's slow database calls wait behind each other, not in front of everyone else's. Work started from inside work runs at once, and work that waited half a second for its turn starts whatever the limits say, so a body blocked on work queued behind it never holds anything up for long.

A page whose lane falls behind takes every revision waiting for it in one job and renders once, with the latest state. A page whose socket is slow keeps a bounded queue of what it has not acknowledged (ADR 0032): when it is full, what changes waits as dirty, and the latest render goes when the client catches up, never the steps in between.

## Fine-grained revisions

Inside one graph a store write runs only what read the parts it wrote: that is what Solid is for. Between graphs a revision carried a deep store's whole snapshot, and every page reconciled its copy with it, so a post to a 150-line room had each page walk all 150 lines to find the one that came, then the list's run looked at each line again, and its pass and patch at each row's scope. The store's own write knew what changed; a thousand pages worked it out again.

**What a revision carries.** The snapshot stays, for a page that subscribes, one shown again after it was hidden, one that missed a revision, and a check of what a click was rendered from. Beside it, each revision of a store carries what changed since the revision before (`Changes`), worked out once on the store's lane by comparing the two snapshots by identity, which they share for every part that did not change: a field, a map's key or a set's element written, with its new value; for a list, the elements that stayed (the same object, or the same id where their class has one, as reconcile pairs them) in the order they stayed, and splices for what went and came around them; and below a field or a map's value that is still the same kind of object, what changed there. A map or set with an order of its own, the order its keys came in or a sorted one, changes only when the keys that came land after those that stayed, in that order: a copy adds them at the end, and one over the wire holds an insertion-ordered map whatever the store holds. Otherwise it is written whole. A list's element that is another object with the same id is written into its slot whole, which tells what reads the slot or the list's order, a keyed list among them, and not field by field, which would tell only what read those fields of an object a row was handed before. What changed writes as JSON, each value read back as the type its place declares (`Changes.wire`, `unwire`), which the wire check sends every page's copy through (Ready for more than one server, below).

**How a copy applies them.** A page's copy that has exactly a revision the changes start from writes them into its draft, in the job that takes the revision, so only the nodes of written parts run, as if the page's own code had written them; any other reconciles with the snapshot, as before. Which revision a copy has is told by its root's backing object: the snapshot a reconcile adopted, or the backing the changes were written into, and only when nothing is staged over it. Tests compare every copy that applied changes with the snapshot they stand for.

**A list's positions.** Solid's store moves a list's elements one index at a time. The port has one more primitive, a splice (`Stores.splice`): one copy of the backing array, writing the keys the index writes would, so it runs exactly what they would; a test holds the two equal over random lists, readers and splices. Like the index writes, it leaves the place an element's target records in its list as it was. What a page read in a row is recorded by its element's id where its class has one, and by where it stands now otherwise, so the record does not depend on that place. (Reading an element through its list updates the place, so no case was found where the place went wrong; the id is kept because it does not depend on that.)

**A keyed list follows the changes.** Applying changes to a list records, with the list, what each derive did to it: the backing before, the backing after, and in order the splices and the slots written (`ListLog`). A keyed list whose list went from the backing it last read to the one it has now through such records moves its rows by them, and reads and makes rows only for the slots that came or changed; any other run reads the list, as before. Its pass then moves its rows' scopes the same way and places only those rows, and its patch, when the page has the rows of the pass before, is the rows that went, then each placed row inserted, or moved and patched (`Tab.movedOps`); what the page records of rows is updated only for the rows the patch carried.

**Measured.** On the chat demo (one server, 16 cores, 100 messages a second, a 150-line room), 600 pages: p99 about 65 ms, where the room of 100 lines had about 150 ms before; CPU per page and message about 110 µs, most of it now fixed costs of the message: making its row, disposing the row that went, and sending. Memory per page, after the socket keeps its container's buffer, scopes and tags share empty maps and lists until they hold something, and a keyed list's row keeps what its content cuts out inline (ADR 0036): about 1.1 MB for a 150-line room, from 2.7 MB, with about 1.3 scopes and 5 engine nodes per line. A busy chat on a regular day (`chat-load.mjs` with hidden pages and bursts: 20 messages a second, 100 a second for 2 s of every 10, a third of the pages hidden), on two servers of 3 GB each on the same 16 cores as the client: 2,000 pages, every message reaching every page shown and every hidden page catching up when shown, with a p99 of about 200 ms, on 6.3 cores; at 3,000 pages every message still arrives, and the heaps' full collections take the p99 to about 1.2 s, so memory per page is what limits a server first.

**Lists that copy nothing.** A keyed list's rows, its pass's row scopes, and a store's copies of a list of any length are a `Vec`: a counted tree of chunks, which a copy shares until either side writes, and then only the chunks on the way to what it writes are copied; a run, a pass and a splice write only where the log says, and the places to look at are worked out from the log's operations (`ListLog.placed`), not by looking along the list. A field declared as a list class gets one of its own back (`Kinds.fit`). On the chat demo the lanes' CPU per message is the same for a 750-line room as for a 150-line one, within a tenth.

## Ready for more than one server

A shared store lives on the server whose page or code first looked it up, and a cluster of servers sharing stores is not built. Few applications need one, but it has to stay possible without changing what applications write: a change of the API for it would cost everyone. So nothing about a shared store may need one server:

- **Every shared value crosses as JSON.** With J2Act.Builder's wire check, which every core test has on (`Harness`), every state a page gets of a shared value, its first and each revision, crosses as JSON and back as the type its field declares, a store's changes as JSON too (`Wire`), and the page applies what came back. A value that cannot make the trip reaches the page as an error, so a test of a page that keeps one fails.
- **Writes come from anywhere,** a store's own methods, a helper's business logic, any code that has the store. Between servers such code could not run where the store is; what would cross is what a write changed, the changes revisions already carry, applied in order where the store lives. Nothing about writing a store would change.
- **A page's writes to two stores do not land together,** here either: two stores could live on two servers.
- **A click waits for its page by revisions alone,** one number per value, which crosses as easily.
- **No code runs where a store is on someone else's behalf.** The prototype had `onStore(store, body)` for that, sending a lambda; it is gone.

The prototype (#23) built the rest: links between servers over the page socket, leases with epochs in the app's database, discovery, stubs subscribed once per server, a store handed over as a server stops, and clicks checked with the holder. It found most of its bugs there, which is why it is not in.

## Rejected

- **One graph for every user,** or one per room with every viewer in it. A slow load anywhere would hold every page the same change reaches, everyone would share one thread, and a page reading ten rooms would need ten graphs at once.
- **Tabs joining the shared store's graph,** as tabs join their browser's graph today. A tab belongs to one graph, and a page reads many shared stores: several rooms, a guild, a browser.
- **A separate shared value with its own change tracking** (a `Shared<T>` beside Solid's signals). Deep stores would be implemented twice.
- **Other users seeing a write in progress,** as the spike's room-wide `isPending(messages)` did. One member's slow save becomes everyone's, and two saves at once cannot be told apart. A room that wants "Alice is typing" publishes it as a value of its own.
- **Checking permissions by rendering again before a click, with what the page has.** Wrong when the revocation reached the store and not yet the page: the store's published state decides whether the page is behind.
- **Refusing a click whose handler was rendered from anything that changed since.** A click on a button whose region read the message list would be refused whenever someone posted. Waiting for the page to catch up and checking that the element still renders refuses only what the user could no longer click.
- **Waiting only on the parts a click's handler was rendered from** (the prototype). Every read of a store's part had to be recorded, by every way to read a list, a map or a set, and one that was not let a click through on stale data; it also did not see a check inside the handler.
- **Running code where a store is,** as `onStore(store, body)` or lambdas sent to another server. Code would have to travel, and every server run the same build; a write's changes travel as data.
- **Checking when the writes reach the store, and dropping them there.** The click's own handler has run by then, and an action's body, with its saves; and an action accepted at its click would fail at its end.
- **Rendering a fragment once per server and sending the same HTML to every reader whose output would be identical.** j2act sees tracked reads only, so it cannot prove that a fragment read nothing private: a security context in a thread-local, a static or a service call is invisible to it, and one such read would send Alice's HTML to Bob. Most fragments also carry per-tab handler ids. And the saving is small, since a new message renders one row per reader, not the page.

## Considered for later

- **Changes from the database.** A store method saves in a transaction and records which key changed; servers reload what that key's pages read. Fits bookkeeping that the database already keeps correct, and writes from outside j2act. Needs an outbox so a crash between the commit and the notice loses nothing. Close to the reactive database on the backlog.
- **Data types that merge,** such as CRDTs for presence and collaborative text, where every server accepts writes. Each type needs its own rule for conflicts, and protected operations still need one place that orders them.

## Open

- Ordering across stores: a store's own write to another store, such as a channel's effect writing the guild's unread count, reaches a page in two revisions, one per store, as a page's writes to two stores land in two.
- More pages per server for a busy room. `tools/chat-load.mjs` measures it over real sockets, with uneven permissions and readers that stop reading: on 16 cores, with the room's rows kept by id (`each(items, key, row)`, ADR 0036), one server takes 600 pages of a 100-message room at 100 messages a second with a p99 of about 150 ms, and 1,000 pages with one of about 800 ms, every message reaching every page; a reader that stops reading costs about 1 MB, and holds nobody up. Revisions now carry what changed, and copies and keyed lists follow that, copying nothing of the rows that stay (Fine-grained revisions, above): 600 pages of a 150-line room have a p99 of about 65 ms. Still open: less memory per page, now about 1.1 MB for a 150-line room.
