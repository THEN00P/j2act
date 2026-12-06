// Checks examples/counter-javalin in a real browser (ADR 0038):
//   java -jar examples/counter-javalin/target/counter-javalin.jar
//   node tools/javalin-check.mjs http://localhost:8093/counter-javalin/
// What the adapter serves besides (downloads, uploads, the browser cookie, client modules) is in JavalinMountTest.
import { openBrowser } from "./cdp.mjs";

const URL = process.argv[2] || "http://localhost:8093/counter-javalin/";
const b = await openBrowser();
const { cdp, js, until, open, check } = b;

b.run(async () => {
  await open(URL);
  check("the runtime loads from the jar under the context path", await until(`typeof window.j2act !== 'undefined'`));
  check("the slow read streams in down the open response",
    await until(`document.getElementById('greeting')?.textContent === 'Hello from a slow read'`, 5000));
  const counter = `document.getElementById('counter')`;
  await js(`window.__counter = ${counter}; ${counter}.click(); true`);
  check("a click patches over the socket under the context path", await until(`${counter}.textContent === 'Clicked 1'`));
  check("the patch morphs the button in place", await js(`${counter} === window.__counter`));
  check("the app's own endpoint answers beside the pages", await js(`fetch('${URL}api/hello').then(r => r.text())
    .then(t => t === 'hello from Javalin')`));

  // Two tabs of one browser, as sibling frames in a page of the same origin that j2act does not render, so no patch
  // of either page can remove the other: the shared store (ADR 0037) carries a click in one to the other, both ways.
  await cdp("Page.navigate", { url: `${URL}api/hello` });
  await until(`location.pathname.endsWith('/api/hello') && document.readyState === 'complete'`);
  await js(`(() => { for (const id of ['one', 'two']) { const f = document.createElement('iframe'); f.id = id;
    f.src = '${URL}'; document.body.appendChild(f); } return true; })()`);
  const tab = (id) => `document.getElementById('${id}').contentDocument`;
  const everyone = (id) => `Number(${tab(id)}.getElementById('everyone')?.textContent.replace('Everyone clicked ', ''))`;
  const ready = (id) => `!!${tab(id)}?.getElementById('everyone') && !!document.getElementById('${id}').contentWindow.j2act`;
  check("two tabs load", await until(`${ready("one")} && ${ready("two")}`, 5000));
  const before = await js(everyone("one"));
  await js(`${tab("one")}.getElementById('everyone').click(); true`);
  check("a shared store write reaches the other tab", await until(`${everyone("two")} === ${before + 1}`));
  await js(`${tab("two")}.getElementById('everyone').click(); true`);
  check("and the other tab's write comes back", await until(`${everyone("one")} === ${before + 2}`));
});
