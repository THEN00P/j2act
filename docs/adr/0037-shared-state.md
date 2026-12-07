# Shared state across users

> Accepted. Changes ADR 0030's "Browser state" and ADR 0033's "One `Runtime` per browser" and its first rejected alternative. Replaces the "one owner per key" direction at the end of ADR 0033 and in `docs/spikes/shared-scope.md`.

A chat room, a server with channels, a shop's live bookkeeping: state that many people look at and change at once. Until now j2act shared state only between the tabs of one browser. This ADR lets pages of different users read and write the same state, with the same code as state that belongs to one page:

```java
@SharedScoped
public class Chat extends Store {
  final Stored<List<Message>> messages = createStore(new ArrayList<>());
  final Signal<Long> highlighted = createSignal(0L);

  void highlight(long id) { highlighted.set(id); }
}

// in a page
ChatUser user = useSharedStore(ChatUser.class, auth().name());
Chat chat = useSharedStore(Chat.class, chatId);
return () -> div(
  each(chat.messages.get(), Message::getId, message -> div(
    span(message.getText()),
    message.getSender().equals(user.name.get())
      ? button("delete").onClick(e -> ChatHelper.delete(chat, message)) : null)),
  button("Send").onClick(e -> {
    Message sent = ChatHelper.appendAndSave(chat, user, draft.get());
    if (user.admin.get()) chat.highlight(sent.getId());
  }));
```

When someone posts, `messages` changes, and every page that read it renders again under its own user. Each user sees delete buttons on their own messages only. Nobody writes code to send anything to anyone.

## One graph per tab

Each tab has its own reactive graph and its own queue of work. Each shared store has its own graph and queue too, with no page in it.

Separate graphs are what keep users apart. Solid shows async work by holding a change until the loads it started have finished, then showing it all at once. In one graph for everyone, Bob's slow load would hold Alice's page, and all rendering would share one thread. With a graph per tab, Bob's slow load only delays Bob.

## How a change reaches other pages

- **Writes.** A page's writes to a store go to it together when the job that made them ends, for example everything one click handler wrote. The store applies them in one job of its own. An action's writes go when its body ends without an error, and not at all if it fails. Writes can come from anywhere: the store's own methods, a helper class, or any code that has the store.
- **Reads.** Code on a page reads the page's copy of the store, which is what the user sees.
- **Revisions.** When a job of the store ends, the values it changed form a numbered revision. The store sends it to every graph that reads one of those values.
- **Subscribing.** A page's first read subscribes it. The store answers with the current values and their revision in one step, then sends every later revision, so nothing in between is lost. The page applies each revision in one job and renders its own pages.
- **Unsubscribing.** A page unsubscribes when nothing in it reads the value any more.

Published values never change. A deep store (ADR 0035) is published as its snapshot, which keeps the same object for every part that did not change. A page keeps its own copy of a deep store, merged from each snapshot by the rows' `id` where they have one, so what read one row runs again only when that row changed.

`update(fn)` runs `fn` on the store's lane, on what the store has then, so `update(n -> n + 1)` from many pages at once loses nothing. `fn` must only compute the new value, without saving or sending anything (Ready for more than one server, below).

## What other users see of a write

Other pages see what a store has applied, never a write still on its way. The writing page shows its action as pending until it ends, or shows its guess at once with an optimistic value (`createOptimistic`, `createOptimisticStore`). Others see the write once the store has applied it.

An action or handler that throws sends nothing. An action whose write reaches a store that ended meanwhile fails: the write is lost, and the action says so. This differs from Solid, where plain writes stand when an action fails: a page sends a store all of a job's or an action's writes, or none. A body that also saves to the database ends after the save, so the store gets the write only once the database has it.

A click that timed out may still have succeeded. A method that can be retried takes a stable id from its caller, so a retry with the same id can be recognized.

A computed value or query in a shared store runs once for the store, not once per reader. While it loads, each reader sees it pending, and only that reader's own boundaries wait for it.

## Permissions

A handler exists only for an element the page rendered (ADR 0019). A click on anything else is ignored. Since every page renders under its own user, `user.admin.get() ? deleteButton : null` is a permission check. So is a check inside the handler: `if (user.admin.get()) chat.highlight(id)`. Apps write both, and both hold.

Rendering again later is not enough when rights change. A revocation can reach the store before the page hears of it, and a click can arrive in between. So before a click runs, its page catches up:

1. When the click arrives, j2act checks whether another graph changed any shared value the page reads since the page's copy.
2. If so, the click waits until the page has those revisions and has rendered them.
3. Then the click runs if its element still renders. If the element is gone, the click is refused.

Events after a waiting click wait behind it, in order. Both kinds of check then decide on what was true when the click came: the view's, through what it rendered, and the handler's, through the page's copy.

That is the boundary: a click is decided on the revisions the page had when it came. A write can still land between that check and the handler, so a check that must hold even then goes where the write is made.

A client module's callback is checked as a click is. Every message a page sends has one row in a table on the server (`Inbound`): only a click and a callback run app code the page was given, and both go through the same gate, in this order: admitted (rate limit and waiting events), caught up, the user checked again, then whether the handler may run (`Handlers.eligible`):

- unknown, or its component is gone: refused;
- a callback a client action was given outside render: runs while its component is mounted;
- rendered by the latest render: runs;
- dropped by the latest render, whose patch has not gone yet, as when the socket is full: runs if no other graph's revision was applied since the page had that part, as a page's own changes keep a button working until its patch goes (ADR 0032); refused if one was, since it may be what removed it. Which write removed it is not known, so any revision since counts.

The other rows say why they are not intents: a call's result resumes code a handler already started, a navigation is decided by the route's guards, and the rest concern the page's state or the socket.

Following from that:

- **A click can wait for something unrelated,** such as a new message in a busy room. It costs the time the page needs to apply what it would apply anyway. Measured from click to acknowledgement in the room above: a p99 of 61 ms at 160 lines, and of about 630 ms at 760 lines, where the server is near its limit. The prototype (#23) waited only for the parts a button was rendered from, but that needed a record of every way a render reads a list, map or set, and a read that escaped the record let a click through on stale data.
- **A render held by a load counts as not rendered.** A revocation that also starts a load holds the page's render, and the page still shows its old button. A click whose element is part of that held render is decided on that render when it shows, however long the load takes. A hold elsewhere on the page doesn't make the click wait.
- **Clicks after one waiting for a held render don't wait for it.** They run meanwhile, so a load that waits on one of them still lands. The waiting click then runs after them, if its element still renders. A dry run of the held render could decide the click at once, but it would have to copy how the renderer folds regions, makes their nodes and places components, and a mistake there would let a revoked click through. The real render decides.
- **Waiting clicks count toward the tab's event bound.** A load that never ends keeps its clicks waiting, so the events a tab took and hasn't run yet count with its lane's queue against `withMaxQueuedEvents`. A click over the bound is refused at once, as when the queue is full. The click whose handler runs is not waiting, as the lane's running task is not in its queue; a click the lane took off its queue and that waits for the lane, while another thread runs a task as the lane's, is still queued.
- **Catching up is bounded.** A page under steady writes catches up at most four times, then the click runs on what the page shows. A permission that must hold even then needs its check in the handler too.
- **A page's own writes don't count.** A page that has not heard back from its own last click is not behind anyone, so a quick second click on "+1" runs at once.
- **Permissions must read tracked values,** such as a shared store of members or roles. j2act can't tell when a cached boolean or an untracked service call is out of date.
- **A handler belongs to its row.** A row with a key has the key in its handlers' ids. A click on message M's old delete button never deletes message N that moved into its place.
- **A click runs to its end once it starts.** A method that must not finish once rights are gone checks again where it writes. Rendering promises nothing about later.
- **Which stores a page opens is up to the page:** `useSharedStore` is called after whatever check the page makes.

A click's writes to two stores go to each store separately and do not land together. The action ends once both have landed.

## Keys and lifetime

A shared store is a class annotated `@SharedScoped`, identified by its class and a key. The key is any value with `equals` and `hashCode` that serializes, such as a room id, and whose `equals` compares all its fields: Retained State is found by the key's fields, so a key whose `equals` leaves one out would reach the live store and, once it ended, other state. The shared store checks fail on a key equal to an earlier one of its store class whose fields differ, also after the store ended; without them, a lookup of a live store with such a key logs a warning. `useSharedStore(Settings.class)` with no key is the one store of the whole application. The store reads its key with `sharedKey()`, already in its field initializers. j2act makes it with its no-argument constructor and injects its members; it is not a container bean, since no container knows the key. Code outside any tab, such as a message listener, uses `j2act.sharedStore(Chat.class, chatId)`. Each start of a store gets a new identity, so a late click for a room that ended never lands in a new room with the same key.

A store lives while something holds or reads it: a component on a page, a tab's code until the tab ends, or a graph that reads its values. Code that reads a value outside anything reactive, as a click handler does, reads it for its job only; an action reads and guesses through the page's copy until it ends, so it reads back what it guessed though its page shows nothing of it. After that it waits the same grace window a tab has, saves its Retained State (ADR 0026) and ends. A page that starts reading it while it saves, a lookup, or a change to a retained value keeps it: it lives on and saves again when nothing holds it. A write still held there, by an action of the store's own that still runs, is not in that save and keeps it too: it tries again once the write landed, not each time the window passes, and a checkpoint meanwhile saves what it has once, and again once the write landed, not at every interval. A tab's checkpoints do the same. It ends only after the last save queued, such as a checkpoint's of a write that came meanwhile, so the next start of its key has what was saved last. Keys that are equal find the same Retained State: the key is written for its id with a map's entries and a set's members in an order of their own, whatever order they came in. Everything else in it is gone. Shared state is live communication; the database is where data is kept.

A shared store's code can't use what differs between readers: `auth()`, `pathParam()`, `queryParam()`, `useTab()`, a tab or browser store, `navigate()`. The runtime refuses each, and the processor reports it at compile time under javac and ECJ.

## Browser stores

`@BrowserScoped` stores now live on a hub of their own, like shared stores. Tabs of one browser no longer share a graph: each reads the browser's stores like any other hub's. Two tabs can show a change a moment apart when one waits on a slow load. In exchange, a slow tab no longer holds the others, and there is one mechanism instead of two.

## Hidden pages

A hidden page, or one that lost its socket, gets no revisions. When it is shown again, it gets the state each value is in then. Each store value keeps its last 16 revisions' changes, so a page that missed only those applies them. A page hidden longer compares its copy with the snapshot, once, as it is shown. A click on a hidden page gets the revisions it waits for. `liveWhileHidden()` keeps a page updating, for an unread count in its title.

## Security

The graph is the boundary between users. A tab's graph holds one tab under one user: its component state, tab stores and form fields live there and nowhere else. A shared store's graph holds no user, and its code can't read anything that differs between readers. So a render only ever runs as its own tab's user, and nothing private enters a shared store unless the app writes it there.

Logs and errors never print a store's values.

## Load

- **Blocking work** (`async(...)` bodies, action bodies, transfers) may use only part of the executor, so rendering and stores always have threads. That part is three quarters of the threads a pool is sure to run, or 8 threads when j2act cannot see the pool's size. A pool starts threads past its core only when its queue refuses a task, so with room in the queue, bounded or not, a render would wait behind blocking work holding every core thread: the share is of the core, and of the maximum only for a queue that hands tasks over (a `SynchronousQueue`, Spring's queue capacity 0). It is at least one task, so a pool of one core thread keeps nothing back for rendering: give j2act a pool of a few threads. The executor must never make its caller wait for room: j2act hands it tasks from its own threads, which such a limit counts, so a caller could wait for itself. It may refuse a task instead. A refused piece of blocking work fails what waits on it (the action or the load). `Work` hands tasks over holding no lock and gives a refused task's room back in a loop, so thousands of refusals in a row lose none, and anything `execute` throws counts as a refusal. The engine's own tasks (a lane's drain, a sweep, a deletion) must run, so a refused one goes again every 50 ms from the sweeper until it is taken (`J2Act.submit`). A pool whose rejection policy is not a refusal (`AbortPolicy`) runs tasks on its caller or discards them with nothing hearing of it: `withExecutor` refuses such a `ThreadPoolExecutor`. Spring's adapter does not hand one over either, as Spring's `ThreadPoolTaskExecutor` or a plain pool, nor a concurrency-limited `SimpleAsyncTaskExecutor`; j2act runs on its own pool and logs why. An adapter that knows its executor gives the share with it (`withExecutor(executor, share)`): Spring from its task executor, with no limit for virtual threads, and Javalin with no limit for its virtual threads. The share belongs to that executor, so an app handing over another one gets that one's, and handing over the same one again keeps it; the app's own `withBlockingWork` wins over both, and on Jakarta EE the context parameter `j2act.blockingWork` sets it.
- **Within that part, each tab or store takes turns,** at most four tasks at once (`withBlockingWorkPerTab`). One user's slow calls wait behind each other, not in front of everyone else's. Work never waits for work that cannot start. Work started from inside work starts at once and counts as its owner's, so the owner's next turn waits for it. A body that joins an `async(...)` that has not started (`join()` on its future) runs it on its own thread, as a fork-join pool does, so a chain of loads each waiting for the next needs no pool thread beyond the first. `get()` stays an interruptible wait and never runs the load: an interrupt meant for its caller would otherwise stop the load for everyone waiting on it. A thread waiting in `get()` is parked, so the overdue rule below starts work queued behind it. And when every task holding a limit, the app's or the owner's, is parked (waiting for a future, a latch or a lock, with a deadline or not, as a body waiting for queued work is), the oldest task that has waited half a second starts over that limit, one per owner and check. Tasks that are running, as in a call to a database, are going on, and work behind them waits, so the pool's other threads stay with rendering.
- **A page that falls behind** applies every waiting revision in one job and renders once.
- **A page with a slow socket** keeps a bounded queue of unacknowledged messages (ADR 0032). When it is full, the page renders the latest state once the client catches up, never the steps in between.

## Revisions that carry what changed

Within one graph, a write runs only what read the parts it wrote; that is what Solid is for. Between graphs, sending a whole snapshot made every page compare its copy with it: a post to a 150-line room had a thousand pages each walk 150 lines to find the new one. So a revision also carries what changed, worked out once by the store:

- **What changes look like** (`Changes`). Fields, map keys and set members written, with their new values. For a list, splices around the elements that stayed. For a nested object, what changed inside it. An ordered map or set whose new keys don't come last is sent whole. So is a list element replaced by another object with the same id.
- **How a page applies them.** A page whose copy is at exactly the revision the changes start from writes them into its copy. Only what read the written parts runs again. Any other page compares with the snapshot, as before. Tests compare every copy that applied changes with the snapshot it stands for. What goes into a copy whole, a value put, an element spliced in, a snapshot to compare with, goes in as a copy of its own, sharing nothing with the snapshot: a list the store moved to another key is still the object the copy holds under the old one, and one object at two places is one object (ADR 0035), so the copy would change both where the store changed one. A copy holds an object at two places only where the store does, and where the store does, the copy does too: a snapshot keeps the object of what nobody wrote, so a copy keeps its own object for each snapshot object it took while that object lives (`StoreMirror.Copying`), and one object put at two places, in one revision or over several, is one object on the copy, as on a copy that took the whole snapshot. So the changes put an object whole where it joins another place (an object the store held elsewhere, or one it now holds at two places) or where the object that was there stays at another, and an object changed in place stands for what it became, so putting that elsewhere later is the same object too; `ChangesTest` holds random writes to the store and a copy equal to plain Java maps and lists. A first answer that comes after the page first read the store, while it loaded, is taken as any other, so the next revision applies its changes. A change below such an object sends it whole. A shallow store's copy is shallow too, serving what its slots hold by reference as the store does, and its changes replace a slot's value whole.
- **Lists.** Solid's store moves list elements one index at a time. The port adds one primitive, a splice (`Stores.splice`), which triggers exactly what the equivalent index writes would; a test checks that on random lists.
- **Keyed lists follow the changes.** A list records the splices applied to it (`ListLog`). A keyed list then moves its rows by them and makes rows only for elements that came or changed. Its patch is just those operations (`Tab.movedOps`).
- **Lists that copy nothing.** Rows, row scopes and a store's copied lists are a `Vec`, a list whose copies share everything until one side writes.

Measured with `tools/chat-load.mjs` on one server with 16 cores and a 3 GB heap: 560 pages of one room, 100 messages a second for 30 seconds, every message reaching every page. `-Dj2act.revisions=snapshots` turns changes off, for comparison:

| Room | Server CPU, changes | Server CPU, snapshots | Delivery p50 / p99, changes | Delivery p50 / p99, snapshots |
|---|---|---|---|---|
| 160 lines | 178 s | 276 s | 3 / 71 ms | 26 / 93 ms |
| 760 lines | 230 s | 350 s | 6 / 685 ms | 296 / 1,219 ms |

Changes save about a third of the CPU, and keep a 760-line room under a second. They need snapshots to share every object nothing changed: before the store kept objects that were only read inside an `update(...)` (#26), a delete walking the list made every row look changed, and the two columns were the same.

## Ready for more than one server

A shared store lives on the server that first looked it up. A cluster of servers sharing stores isn't built, and few apps need one. But a cluster should stay possible without changing what apps write: an API change later would cost every app for a feature few use. That is a design goal, not a promise: until a cluster is built and tested under contention, retries and failures, it can't be. So nothing about shared stores may depend on one server, and two checks hold apps to that where they are written and tested.

The checks are on when the app's store classes load from a class folder, as they do under a test runner, in an IDE and in a build's run, and off when they load from a jar or a WAR, as a deployed app's do. `J2Act.Builder.withSharedStoreChecks`, the system property `j2act.sharedStoreChecks`, the Spring property `j2act.shared-store-checks` or the Jakarta context parameter `j2act.sharedStoreChecks` turn them on or off. They cost a JSON round trip per revision per page.

- **Every shared value crosses as JSON.** Each state of a shared value a page gets, its first and every revision, goes through JSON and back as the type its field declares, changes included (`Wire`). A value that can't make the trip reaches the page as an error. So a store holding something JSON can't carry fails in development, not on the day a cluster is turned on. The processor also warns at compile time, under javac and ECJ, about a shared store's field whose type JSON can't carry or read back: a function, an `Object`, an interface or abstract class, a class without a no-argument constructor, or one that holds such a thing.
- **`update(fn)` runs `fn` twice.** On a shared or browser store, `fn` first runs once on a copy no one sees, then for real. In a cluster, a server would run `fn` on its own copy and send the result with the revision it started from. When the store has moved on, `fn` runs again on newer values. Sending only what `fn` changed would lose writes: two servers each turning 0 into 1 leave 1, not 2. So `fn` must only compute the value. That is the app's obligation. Running it twice is a diagnostic, not a guarantee: a function that saves or sends something does it twice, which a test or a developer can notice, but nothing fails.

Other choices follow the same rule:

- **Writes come from anywhere** and are never tied to where code runs: there is no way to run code where a store lives.
- **A page's writes to two stores don't land together,** since two stores could live on two servers.
- **A click waits by revision numbers alone,** which cross between servers easily.

How a cluster would place stores, lease them and resolve a write that has to run again is left for when one is built. The prototype (#23) built links between servers, leases in the database, discovery and hand-off. Most of its bugs were there, which is why none of it is in.

## Rejected

- **One graph for everyone,** or per room. A slow load anywhere would hold every page the change reaches, all on one thread.
- **Tabs joining the store's graph,** as they once joined their browser's. A tab can belong to only one graph, and a page reads many stores.
- **A separate shared value type** (`Shared<T>`) beside Solid's signals. Deep stores would exist twice.
- **Showing others a write in progress.** One member's slow save would become everyone's. A room that wants "Alice is typing" publishes that as a value of its own.
- **Checking a click by rendering the page again with what it has.** Wrong when the revocation has reached the store but not the page.
- **Refusing a click whenever anything changed since its render.** Every post would refuse clicks. Waiting and checking that the button still renders refuses only what the user could no longer click.
- **Waiting only on the parts a button was rendered from** (the prototype). Every way to read a list, map or set had to record its read, and one that didn't let a stale click through. It also missed checks inside the handler.
- **Running code where a store lives,** such as `onStore(store, body)` or lambdas sent to another server. Code would have to travel, and every server would have to run the same build.
- **Dropping a click's writes when they reach the store.** The handler and an action's body, saves included, would have run already.
- **Rendering a fragment once and sending it to every reader with the same output.** j2act sees only tracked reads, so it can't prove a fragment read nothing private, such as a security context in a thread-local. One such read would send Alice's HTML to Bob. The saving is small anyway: a new message renders one row per reader, not the page.

## Considered for later

- **Changes from the database.** A store method saves in a transaction and records which key changed, and pages reload what they read of it. This fits bookkeeping the database already keeps correct. It needs an outbox, so a crash between the commit and the notice loses nothing.
- **Data types that merge,** such as CRDTs for presence and collaborative text, where every server accepts writes. Each type needs its own conflict rule, and protected operations still need one place that orders them.

## Open

- **Ordering across stores.** A store's write to another store reaches a page as two revisions, one per store.
- **Memory per page.** It limits a server first: 900 pages of a 760-line room ran out of a 3 GB heap.
