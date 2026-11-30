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

## Permissions are what was rendered

A handler exists only for an element the page rendered (`Handlers`, ADR 0019), and a click on anything else is ignored. With every page rendered under its own user, `user.isAdmin() ? delButton() : null` is the permission check, and `delete` needs none of its own.

Rendering again later is not enough when rights change, because the change can reach the store before the page hears of it, and the click can arrive in between. So every render notes what it read of other graphs and what it saw: a value as it was, and a deep store's part by its path from the store's root, with list rows named by their `id` field, or by position when their class has none. When a click arrives, j2act compares what its handler's region and the regions around it saw with the state the stores last published. If one of them changed, the page is behind: the click waits until the page has the revisions that changed it and has rendered again, and then runs if its element still renders, or is refused if it does not, as a click on a button that is gone. Events after a waiting click wait behind it, in order. A value the page stops reading counts as had, so what waits on it goes on; a part whose store no longer publishes anything to compare with cannot be told to hold, and its click is refused. The developer writes the rule once, in the view.

Following from that:

- What decides that an element shows is read in the regions around it, so those count. A region further out also reads the list it renders, its length and its other rows, which say nothing of a button in one row: only the reads that are not of a list's or a map's elements count from regions further out. A new message never makes a click on another message's button wait. In a build that is not enhanced, the whole view is one region, so a click waits whenever anything its view read changed, a few milliseconds for the page to catch up.
- Every way to read a store's list, map or set says what it read: an element or a field by its value, whether a map or a set holds a key (`containsKey`, `contains`, or a member a walk gave) by whether it is still there, `size()` or `isEmpty()` by how many, and a search that found nothing (`contains`, `indexOf`, `containsValue`, and `lastIndexOf` always) by how many too, since one more could be it. Walking, copying or streaming a collection reads each element it gives and, once it reached the end, how many there are; that end counts only in the region that walked, not in regions further out, so a post holds up no click on another message. A decision made by walking (`stream().anyMatch(...)`) therefore counts only around the button it shows; `contains` decides for what is further in too. A map's null key is a key like any other. A count read in a region around the rows does: how many there are may decide what shows, so a click there waits for the page to catch up. An enhanced build cuts a count in text into a region of its own. `ViewReadsTest` calls every read method `java.util` gives the store's views and fails for one that says nothing.
- What changed only through this page's own earlier writes does not count: a page that has not heard back of its own last click is not behind anyone, so a quick second click on "+1" runs at once. Each published state keeps who wrote it and the few states before.
- What a permission depends on must be a tracked value: `user.isAdmin()` reads a shared store of members or roles, not a cached boolean or an untracked service call. j2act cannot tell when an untracked answer is out of date.
- A handler belongs to its target. A row rendered with a key (`withKey`) has the key in its handlers' path, so when another message is shown there, its handlers get new ids, and an old click on the delete button of message M never deletes message N that moved into its row. A row with no key keeps its position's ids, as the processor's warning about missing keys says; the check above still waits for a page whose rows moved.
- A click the check let through, and the writes it makes, run to their end, also an action's, whose writes go to the store when its body ends. A revocation the store published before the click arrived makes the click wait and, without its button, refuses it. A method that must not finish once rights are gone checks again itself; rendering promises nothing about later.
- Which stores a page may open is also decided by the page: `useSharedStore(ChatRoom.class, roomId)` is called after whatever check the page makes, and a page that never opened the room has no handlers into it.

A check is as fine as the reads. With the enhancer (ADR 0036), each child expression is a region and each field read of a store row is its own: the delete button of message M depends on the reader's role, read in `user.isAdmin() ? delButton() : null`, and the edit button on M's owner, read in `user.isMessageOwner(message) ? editButton() : null`. A post that adds message N makes neither wait; a change to M's owner makes the edit button's click wait, and the reader's role the delete button's.

A click's writes to several stores land in all of them at once: a page's graph waits for each store's lane, in one order every lane keeps, and applies every batch before any store publishes. A store's own writes to other stores go as a job of their own to each.

## Keys and lifetime

A shared store is identified by its class and a key, and the class is annotated `@SharedScoped`. The key is any value with `equals` and `hashCode` that serializes: a room id, a guild id, a shop id. `useSharedStore(Settings.class)`, with no key, is the one store of the whole application. The store reads its key with `sharedKey()`, already in its field initializers, to load what it is for. It is no container bean, since a key is no context a container knows: j2act makes it with its no-argument constructor and injects its members, as Spring's `autowireBean` and CDI's injection target do. Code outside any tab, such as a message listener, reaches it with `j2act.sharedStore(ChatRoom.class, roomId)`. Each time a store starts, it gets a new identity besides its key, so a delayed click meant for a room that ended never lands in a new room with the same key.

What looked a store up holds it: a component until it leaves the page, other code of a tab until the tab ends, a store until it ends itself. A store also lives while any graph reads one of its values. When nothing holds or reads it any more, it waits the grace window a tab has, then saves its `retainedState` as browser snapshots are (ADR 0026, 0030) and ends; that comes back when the key is looked up again. Everything else is gone: shared state is live communication between people, and the database stays where data is kept. State that must not end when nobody is looking, such as an accepted payment, belongs in the database.

A shared store's code cannot use what differs between its readers: `auth()`, `pathParam()`, `queryParam()`, `useTab()`, a tab or browser store, `navigate()`. The runtime refuses each, and the processor reports it as an error at compile time, under javac and ECJ alike.

## Browser state becomes a shared store

`@BrowserScoped` stores live on a hub keyed by the browser cookie, with ADR 0030's identity rules, as shared stores do on theirs. Tabs of one browser no longer share one graph (ADR 0033): each tab is its own graph reading the browser's stores like any other hub's. Two open tabs can show a change a moment apart when one of them waits on a slow load; in exchange, a slow load in one tab no longer holds the others, and there is one mechanism instead of two. In a cluster, a browser's hub is a store of the cluster, as a shared store is: one lease for all its stores, under `browser|` and the cookie's hash, never the cookie. Its tabs can be on any server; the one holding it makes each store when a tab asks for it, and runs its effects once one of its tabs anywhere has a socket. The holder keeps the principal: a server opening the browser says whose tab it has, and a tab of another principal gets a browser of its own, as on one server. `tabCount()` and `requestPause()` count and ask the tabs on every server.

## Hidden pages and moving stores

A page whose tab is hidden, or which lost its socket, is skipped by the graphs it reads, and gets the state each value is in once it is shown; a server whose pages are all hidden stops hearing that value from the holder. A click on a hidden page that has to catch up gets the revisions it waits for. `liveWhileHidden()` keeps a page getting every change, for an unread count in its title.

A server that stops (`leaveCluster()`, which Spring calls before its web server stops and `close()` calls otherwise) hands each store it holds to another server that answers: the lease goes over (`SharedLeases.handOver`), and the store's plain values go as JSON beside its Retained State, with its generation, its revision number and the batches it applied, each with how it went: one that comes again there is answered as it was here, a failure as a failure. A server that does not take it gives the lease back, and the next one is asked. A take with no answer is not a refusal: the server that stops asks whether it took the store (`untake`), which also makes it refuse that take if it has not started it. Only a no takes the lease back; with no answer, or while it is still taking it, the lease stays there and the store ends here with its Retained State saved, as after a crash there, so two servers never hold it. Batches that reach it after it froze are answered as moved and sent again where it went; its readers hear where and go on there. A crash still loses what was not saved.

What a held store has, and how each part reaches the server that holds it next, as it is handed over and after a crash. Everything a hand-off carries is one object, `SharedHub.Handed`, written whole and read whole; `HandedTest` fails for a field the message does not carry. A part held anywhere else must have a row here.

| Part | Handed over | After a crash |
|---|---|---|
| Its key, or a browser's id, storage, principal and auth | in `Handed` | from the lookup or the open that starts it there |
| Plain values, Retained State | in `Handed` | Retained State as last saved; plain values start anew |
| Values that came with it and were not asked for yet (a browser's stores no tab opened since) | in `Handed`, under what is here now | Retained State as last saved |
| Generation, revision | in `Handed`: the same instance, revisions go on | a new generation: stubs start over, and their unanswered batches fail as unknown |
| Batches applied, with how each went | in `Handed`, answered there as here | not needed: a batch is for one generation |
| The lease | `handOver`, epoch fenced | taken once it lapsed, epoch fenced |
| What reads it and what holds it on other servers | each stub hears `moved` and opens and subscribes again | each stub finds the link gone or the store `gone`, asks the lease and opens again |
| Batches in flight | answered as moved, sent again where it went | fail as unknown past `callTimeout`, or at once with the new generation |
| Writes from this server's own pages and code once it froze | refused: the action they came from fails (`Cell.refuseWhileMoving`) | lost with the server |
| What is computed from its values | computes again | computes again |

## Security

The graph is the boundary between users. A tab's graph holds one tab under one user: its component state, tab stores and field values, including what someone typed into a password field, live there and nowhere else. A shared store's graph holds no user at all, and its code cannot read `user`, a tab store or anything else that differs between readers. So a render can only ever run as the user of the tab it belongs to, and nothing private enters a shared store unless the application's own code writes it there. This is stricter than ADR 0033's one graph per browser, where code that runs later has to say which tab it belongs to (`Tracking.in`).

Logs and errors never print a store's values, as Retained State keeps snapshots out of logs.

## Load

Separate graphs keep users apart only if their work does not compete for the same threads. The lanes have to run where the container's context is, on its executor (ADR 0017), and so does blocking work: `async(...)` bodies, action bodies and transfers. So blocking work may use only part of the executor, three quarters of a pool whose size j2act can see and 8 threads of one it cannot (`withBlockingWork`; j2act-spring takes it from Spring's task executor, no limit for one of virtual threads, and on Jakarta EE the context parameter `j2act.blockingWork` sets it), and the rest is always there for rendering and stores. Within that part each tab or store takes turns, at most four of its tasks at once (`withBlockingWorkPerTab`): one user's slow database calls wait behind each other, not in front of everyone else's. Work started from inside work runs at once, and work that waited half a second for its turn starts whatever the limits say, so a body blocked on work queued behind it never holds anything up for long.

A page whose lane falls behind takes every revision waiting for it in one job and renders once, with the latest state. A page whose socket is slow keeps a bounded queue of what it has not acknowledged (ADR 0032): when it is full, what changes waits as dirty, and the latest render goes when the client catches up, never the steps in between.

## Fine-grained revisions

Inside one graph a store write runs only what read the parts it wrote: that is what Solid is for. Between graphs a revision carried a deep store's whole snapshot, and every page reconciled its copy with it, so a post to a 150-line room had each page walk all 150 lines to find the one that came, then the list's run looked at each line again, and its pass and patch at each row's scope. The store's own write knew what changed; a thousand pages worked it out again.

**What a revision carries.** The snapshot stays, for a page that subscribes, one shown again after it was hidden, one that missed a revision, and a check of what a click was rendered from. Beside it, each revision of a store carries what changed since the revision before (`Changes`), worked out once on the store's lane by comparing the two snapshots by identity, which they share for every part that did not change: a field, a map's key or a set's element written, with its new value; for a list, the elements that stayed (the same object, or the same id where their class has one, as reconcile pairs them) in the order they stayed, and splices for what went and came around them; and below a field or a map's value that is still the same kind of object, what changed there. A map or set with an order of its own, the order its keys came in or a sorted one, changes only when the keys that came land after those that stayed, in that order: a copy adds them at the end, and one over the wire holds an insertion-ordered map whatever the store holds. Otherwise it is written whole. A list's element that is another object with the same id is written into its slot whole, which tells what reads the slot or the list's order, a keyed list among them, and not field by field, which would tell only what read those fields of an object a row was handed before. Across servers the holder sends what changed instead of the snapshot when the other server has the revision it starts from, as JSON, each value read back as the type its place declares, and that server applies it to its snapshot, copying only what it touches; a revision it cannot apply makes it subscribe again for the whole value.

**How a copy applies them.** A copy, a page's or another server's, that has exactly a revision the changes start from writes them into its draft, in the job that takes the revision, so only the nodes of written parts run, as if the page's own code had written them; any other reconciles with the snapshot, as before. Which revision a copy has is told by its root's backing object: the snapshot a reconcile adopted, or the backing the changes were written into, and only when nothing is staged over it. Tests compare every copy that applied changes with the snapshot they stand for.

**A list's positions.** Solid's store moves a list's elements one index at a time. The port has one more primitive, a splice (`Stores.splice`): one copy of the backing array, writing the keys the index writes would, so it runs exactly what they would; a test holds the two equal over random lists, readers and splices. Like the index writes, it leaves the place an element's target records in its list as it was. What a page read in a row is recorded by its element's id where its class has one, and by where it stands now otherwise, so the record does not depend on that place. (Reading an element through its list updates the place, so no case was found where the place went wrong; the id is kept because it does not depend on that.)

**A keyed list follows the changes.** Applying changes to a list records, with the list, what each derive did to it: the backing before, the backing after, and in order the splices and the slots written (`ListLog`). A keyed list whose list went from the backing it last read to the one it has now through such records moves its rows by them, and reads and makes rows only for the slots that came or changed; any other run reads the list, as before. Its pass then moves its rows' scopes the same way and places only those rows, and its patch, when the page has the rows of the pass before, is the rows that went, then each placed row inserted, or moved and patched (`Tab.movedOps`); what the page records of rows is updated only for the rows the patch carried.

**Measured.** On the chat demo (one server, 16 cores, 100 messages a second, a 150-line room), 600 pages: p99 about 65 ms, where the room of 100 lines had about 150 ms before; CPU per page and message about 110 µs, most of it now fixed costs of the message: making its row, disposing the row that went, and sending. Memory per page, after the socket keeps its container's buffer, scopes and tags share empty maps and lists until they hold something, and a keyed list's row keeps what its content cuts out inline (ADR 0036): about 1.1 MB for a 150-line room, from 2.7 MB, with about 1.3 scopes and 5 engine nodes per line. A busy chat on a regular day (`chat-load.mjs` with hidden pages and bursts: 20 messages a second, 100 a second for 2 s of every 10, a third of the pages hidden), on two servers of 3 GB each on the same 16 cores as the client: 2,000 pages, every message reaching every page shown and every hidden page catching up when shown, with a p99 of about 200 ms, on 6.3 cores; at 3,000 pages every message still arrives, and the heaps' full collections take the p99 to about 1.2 s, so memory per page is what limits a server first.

**Lists that copy nothing.** A keyed list's rows, its pass's row scopes, and a store's copies of a list of any length are a `Vec`: a counted tree of chunks, which a copy shares until either side writes, and then only the chunks on the way to what it writes are copied; a run, a pass and a splice write only where the log says, and the places to look at are worked out from the log's operations (`ListLog.placed`), not by looking along the list. A field declared as a list class gets one of its own back (`Kinds.fit`). On the chat demo the lanes' CPU per message is the same for a 750-line room as for a 150-line one, within a tenth.

## More than one server

The developer's code does not change. `withCluster(Cluster.builder().self(url).discovery(...).build())`, or the `j2act.cluster.*` properties on Spring and context parameters on Jakarta EE, makes servers a cluster. Each shared store lives on one of them, the holder of its lease; every other server whose pages read it has a stub of it, a hub whose values come from the holder, subscribed once however many of its users watch, and whose pages read the stub as they read any hub. For a 20,000-user chat on 20 servers, one message is 20 updates between servers, then each server renders its own users.

**Links.** Servers talk over the j2act socket pages use, `/_j2act/ws`, each connecting to the other with the JDK's WebSocket client: no port to open and nothing in the adapters. Before anything else, both ends prove they have the cluster's secret: a keyed hash of what it answers as (the welcome or the proof), both ends' nonces in their order and its own id, so a hash one end gives stands for nothing else, on that link or another. A message longer than a frame goes in parts, and only on a link that proved itself, a few at a time. Two servers that connect to each other at once keep the link opened by the one whose URL sorts first, both ends alike. A value a stub marked pending when its link went takes the holder's state back at the very revision it had, as a new subscription answers when nothing changed meanwhile. Links are pinged every second; one silent for five seconds counts as gone, its server counts out of the cluster until it answers again, and what depended on it hears so.

**Finding each other** is a `ClusterDiscovery`: `StaticDiscovery` (a fixed list), `SeedDiscovery` (a few servers, and every server they tell of), `DnsDiscovery` (what a name resolves to, as a headless service has it) and j2act-retained-jdbc's `DatabaseDiscovery` (each server's row in the app's database, which keeps the cluster's secret too, so nothing needs configuring but each server's URL).

**Leases.** A store's lease names its holder for a term it renews, with an epoch that rises with each new holder. j2act-retained-jdbc's `DatabaseLeases` keep them in the app's database: a lapsed lease is taken by raising its epoch where it is still what was read, so of two servers asking at once one gets it, and a holder cut off from the others renews nothing and loses the store. Without a database, each store's lease is kept by its home, the server up now whose URL hashes highest with the store's id; a home that has not heard of a store asks the others whether one holds it before it grants it. Across a network split each side then has a home, so a store can have a holder on each side until the split heals, which `DatabaseLeases` rule out. The first lookup of a store on a server waits for its lease. A renewal that fails, as on a blip of the database or the home, is tried again while the term lasts. Whatever happens to a renewal, a refused thread or a call that hangs, the holder ends the store when the term runs out unrenewed, a little before by its own clock, and applies no other server's batch past it; `DatabaseLeases` renews only a term that still lasts and takes over only one still lapsed, so a renewal and a takeover can never both land. A batch's id is answered as the first time for longer than its sender sends it again, however many batches come meanwhile. A holder that loses its lease, refused or with its term run out, ends the store there at once, saving nothing, and its readers hear it is gone. Its own pages that use the store mount again, their Retained State saved first as on a shutdown: their components hold the store object that ended there, and look it up anew where its lease is now. A home asks the others outside its lock, so renewals of other stores never wait on those answers.

**A holder that dies.** Its stubs show their last values as pending and their writes fail. Once the lease has lapsed, the next server to ask takes the store, which starts there from its Retained State, and the stubs go on with it; everything else it held is gone, as shared state is live communication. A store's lease term is how long it is gone, 15 seconds by default (`term`).

**Writes** go to the holder as one batch per job of the stub's, which carries a tab's job's or action's writes there. A value set travels as JSON of its field's type. `update(fn)`, `Stored.update(change)` and `onStore(store, body)` take serializable lambdas (`Signal.Update`, `Stored.Change`, `Reactive.OnStore`), which travel as their class and method with what they capture in JSON:

- What a lambda captures must be a value the JSON codec carries by its class, such as a String, a number, an enum, a record or a bean, or a shared store, which is the store itself on the holder. A component, a collection, a service or a lambda fails where the lambda is written, saying what it captured and why.
- The holder runs only application code: the capturing class must be a store or a component of the application, or in a package allowed with `allowRemoteCode(...)`, never the JDK's or j2act's own.
- Each lambda carries a hash of its class's bytes; one from another build of the application is refused, since every server of a cluster has to run the same build.
- A batch has an id. The holder applies a batch at most once, answering one that comes again as it answered the first; the stub sends a batch again over a new link until the holder answers or `callTimeout` (10 s) runs out, and then what made it fails, with its outcome unknown. An action ends when the holder answered and its revision reached the page.
- Since the holder decides when a lambda runs, and a lambda may run more than once where it is written and where it is applied, nothing it does outside the value should matter: no saving, no sending, no counting.

`onStore(store, s -> s.postUnlessClosed(text))` runs a domain method on the holder against the real instance, for reads and writes that belong together; on one server it runs on the store's lane.

**Permissions across servers.** A click on a stub's server whose region read a part of the store is checked with the holder, at the revisions the stub has: when the holder changed a part since, the click waits until the stub and the page have it, and runs only if its button still renders.

## Rejected

- **One graph for every user,** or one per room with every viewer in it. A slow load anywhere would hold every page the same change reaches, everyone would share one thread, and a page reading ten rooms would need ten graphs at once.
- **Tabs joining the shared store's graph,** as tabs join their browser's graph today. A tab belongs to one graph, and a page reads many shared stores: several rooms, a guild, a browser.
- **A separate shared value with its own change tracking** (a `Shared<T>` beside Solid's signals). Deep stores would be implemented twice.
- **Other users seeing a write in progress,** as the spike's room-wide `isPending(messages)` did. One member's slow save becomes everyone's, and two saves at once cannot be told apart. A room that wants "Alice is typing" publishes it as a value of its own.
- **Checking permissions by rendering again before a click, with what the page has.** Wrong when the revocation reached the store and not yet the page: the store's published state decides whether the page is behind.
- **Refusing a click whose handler was rendered from anything that changed since.** A click on a button whose region read the message list would be refused whenever someone posted. Waiting for the page to catch up and checking that the element still renders refuses only what the user could no longer click.
- **Checking when the writes reach the store, and dropping them there.** The click's own handler has run by then, and an action's body, with its saves; and an action accepted at its click would fail at its end.
- **Rendering a fragment once per server and sending the same HTML to every reader whose output would be identical.** j2act sees tracked reads only, so it cannot prove that a fragment read nothing private: a security context in a thread-local, a static or a service call is invisible to it, and one such read would send Alice's HTML to Bob. Most fragments also carry per-tab handler ids. And the saving is small, since a new message renders one row per reader, not the page.

## Considered for later

- **Changes from the database.** A store method saves in a transaction and records which key changed; servers reload what that key's pages read. Fits bookkeeping that the database already keeps correct, and writes from outside j2act. Needs an outbox so a crash between the commit and the notice loses nothing. Close to the reactive database on the backlog.
- **Data types that merge,** such as CRDTs for presence and collaborative text, where every server accepts writes. Each type needs its own rule for conflicts, and protected operations still need one place that orders them.

## Open

- Ordering across stores: a store's own write to another store, such as a channel's effect writing the guild's unread count, reaches a page in two revisions, one per store. A click is checked against both stores' published states at once, and a page's writes to both land at once.
- More pages per server for a busy room. `tools/chat-load.mjs` measures it over real sockets, with uneven permissions and readers that stop reading: on 16 cores, with the room's rows kept by id (`each(items, key, row)`, ADR 0036), one server takes 600 pages of a 100-message room at 100 messages a second with a p99 of about 150 ms, and 1,000 pages with one of about 800 ms, every message reaching every page; two servers took 360 pages at 50 a second with one of 500 ms before keyed rows; a reader that stops reading costs about 1 MB, and holds nobody up. Revisions now carry what changed, and copies and keyed lists follow that, copying nothing of the rows that stay (Fine-grained revisions, above): 600 pages of a 150-line room have a p99 of about 65 ms. Still open: less memory per page, now about 1.1 MB for a 150-line room.
