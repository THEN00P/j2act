// Checks examples/counter-javalin in a real browser (ADR 0038):
//   java -jar examples/counter-javalin/target/counter-javalin.jar
//   node tools/javalin-check.mjs http://localhost:8093/counter-javalin/
// What the adapter serves besides (downloads, uploads, the browser cookie, client modules) is in JavalinMountTest.
import { openBrowser } from "./cdp.mjs";

const URL = process.argv[2] || "http://localhost:8093/counter-javalin/";
const b = await openBrowser();
const { js, until, open, check } = b;

b.run(async () => {
  await open(URL);
  check("the runtime loads from the jar under the context path", await until(`typeof window.j2act !== 'undefined'`));
  check("the slow read streams in down the open response",
    await until(`document.getElementById('greeting')?.textContent === 'Hello from a slow read'`, 5000));
  const counter = `document.getElementById('counter')`;
  await js(`window.__counter = ${counter}; ${counter}.click(); true`);
  check("a click patches over the socket under the context path", await until(`${counter}.textContent === 'Clicked 1'`));
  check("the patch morphs the button in place", await js(`${counter} === window.__counter`));
  // A second tab, an iframe of the same page: the shared store (ADR 0037) reaches it, and its clicks come back.
  const everyone = (doc) => `Number(${doc}.getElementById('everyone')?.textContent.replace('Everyone clicked ', ''))`;
  const frame = `document.getElementById('second').contentDocument`;
  await js(`(() => { const f = document.createElement('iframe'); f.id = 'second'; f.src = '${URL}'; document.body.appendChild(f); return true; })()`);
  check("a second tab loads", await until(`!!${frame}?.getElementById('everyone') && !!document.getElementById('second').contentWindow.j2act`, 5000));
  const before = await js(everyone("document"));
  await js(`document.getElementById('everyone').click(); true`);
  check("a shared store write reaches the other tab", await until(`${everyone(frame)} === ${before + 1}`));
  await js(`${frame}.getElementById('everyone').click(); true`);
  check("and the other tab's write comes back", await until(`${everyone("document")} === ${before + 2}`));
  check("the app's own endpoint answers beside the pages", await js(`fetch('${URL}api/hello').then(r => r.text())
    .then(t => t === 'hello from Javalin')`));
});
