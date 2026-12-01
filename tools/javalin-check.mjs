// Checks examples/counter-javalin (java -jar examples/counter-javalin/target/counter-javalin.jar), e.g.
//   node tools/wildfly-check.mjs http://localhost:8093/counter-javalin/
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { openBrowser, sleep } from "./cdp.mjs";

const URL = process.argv[2] || "http://localhost:8093/counter-javalin/";
const b = await openBrowser();
const { cdp, js, until, key, open, check, btn } = b;

b.run(async () => {
  await open(URL);
  check("SSR awaited the JDBC queries", await js(`document.body.textContent.includes('people in H2: 9')
    && [...document.querySelectorAll('li')].some(l => l.textContent === 'Ada Lovelace')`));

  await js(`window.__a = ${btn("A:")}; window.__b = ${btn("B:")}; window.__a.click(); true`);
  check("click patches counter A over the socket under the context path", await until(`${btn("A:")}?.textContent === 'A: 1'`));
  check("morph keeps A's node and leaves B alone", await js(`${btn("A:")} === window.__a && window.__b.textContent === 'B: 0'`));

  await js(`document.getElementById('search').focus(); true`);
  for (const ch of "hop") { await cdp("Input.insertText", { text: ch }); await sleep(30); }
  check("debounced search runs JDBC through the Guice-injected repository", await until(`[...document.querySelectorAll('li')]
    .map(l => l.textContent).join('|') === 'Grace Hopper'`));
  check("input keeps focus and value", await js(`document.activeElement.id === 'search'
    && document.activeElement.value === 'hop'`));

  check("the app scheduler's pushes reach the page", await until(`/[2-9] ticks pushed/.test(document.body.textContent)`, 5000));

  await js(`document.getElementById('greet-name').focus(); true`);
  await cdp("Input.insertText", { text: "Javalin" });
  await key("Enter", "Enter", 13, { text: "\r" });
  check("Enter submits the form", await until(`document.body.textContent.includes('Greeting: Hello, Javalin')`));
  const pending = await js(`(() => {
    const b = [...document.querySelectorAll('button')].find(x => x.textContent.trim() === 'Greet');
    b.click();
    return b.hasAttribute('data-pending') && b.textContent.includes('Greeting…');
  })()`);
  check("submit shows pending on the submitter instantly", pending);

  const downloads = mkdtempSync(join(tmpdir(), "j2act-dl-"));
  await cdp("Page.setDownloadBehavior", { behavior: "allow", downloadPath: downloads });
  await js(`document.getElementById('people-export').click(); true`);
  const exported = await until(`document.getElementById('export-status').textContent === 'export: SUCCESS'`, 5000);
  const file = join(downloads, "people.csv");
  for (let i = 0; i < 40 && !existsSync(file); i++) await sleep(50);
  const csv = existsSync(file) ? readFileSync(file, "utf8") : "";
  check("download streams JDBC rows through the plugin under the context path", exported
    && csv.startsWith("name\nAda Lovelace\n") && csv.split("\n").length === 11, JSON.stringify(csv.slice(0, 40)));

  const notes = join(downloads, "notes.txt");
  writeFileSync(notes, "x".repeat(1300 * 1024));
  const { result: { root } } = await cdp("DOM.getDocument");
  const { result: { nodeId } } = await cdp("DOM.querySelector", { nodeId: root.nodeId, selector: "#attach" });
  await cdp("DOM.setFileInputFiles", { nodeId, files: [notes] });
  check("upload chunks POST through the plugin under the context path", await until(`document.getElementById('attach-status')
    .textContent === 'stored notes.txt (${1300 * 1024} bytes)'`, 8000), await js(`document.getElementById('attach-status').textContent`));

  // Client modules (ADR 0022): served by the plugin under the context path, values through Javalin's JSON mapper.
  const timer = `document.getElementById('timer')`;
  check("a client module loads under the context path and mounts", await until(`${timer}?.querySelector('.face') != null
    && ${timer}.getAttribute('data-j2-module').startsWith('/counter-javalin/_j2act/m/')`));
  check("bean props go through Javalin's Jackson mapper", await js(`${timer}.dataset.unit === 's'`));
  check("tick callbacks reach Java and re-render the slot", await until(`/^server saw [0-4] left$/.test(
    ${timer}.querySelector('[data-j2-slot]').textContent)`, 4000));
  await js(`document.getElementById('timer-pause').click(); true`);
  check("onClick(timer::pause, ...) hands its result to Java", await until(`/^paused at [0-9]$/.test(
    document.getElementById('timer-status').textContent)`));
  await js(`document.getElementById('timer-export').click(); true`);
  check("an Upload target posts its Blob through the plugin", await until(`document.getElementById('timer-export-status')
    .textContent === 'exported 14 bytes'`));
  await js(`document.getElementById('timer-restart').click(); true`);
  check("a direct action runs after the patch", await until(`${timer}.querySelector('.face')?.textContent === '2'`));
  check("classic helper scripts run in dependency order under the context path", await js(`${timer}.dataset.graph === 'graph ok'`));
  const moduleUrl = await js(`${timer}.getAttribute('data-j2-module')`);
  const statuses = await js(`Promise.all([
    ${JSON.stringify(moduleUrl.replace("Countdown.client.js", "countdown-face.js"))},
    ${JSON.stringify(moduleUrl.replace("components/Countdown.client.js", "shared/marks.js"))},
    ${JSON.stringify(moduleUrl.replace("Countdown.client.js", "Countdown.class"))},
  ].map(u => fetch(u).then(r => r.status))).then(s => s.join(' '))`);
  check("only the plain client entry is published through the plugin", statuses === "404 404 404", statuses);
  await js(`document.getElementById('timer-note').click(); true`);
  await until(`${timer}.querySelector('.note-badge')?.textContent === 'notes 0'`);
  await js(`window.__note = ${timer}.querySelector('.note-badge'); window.__note.click(); true`);
  check("a live component passed to an action keeps patching inside the client's DOM",
    await until(`${timer}.querySelector('.note-badge')?.textContent === 'notes 1'`)
    && await js(`${timer}.querySelector('.note-badge') === window.__note`));
  await js(`document.getElementById('timer-key').focus(); true`);
  await key("Enter", "Enter", 13, { text: "\r" });
  check("onKeyDown(action, then) runs the action inside the keydown",
    await until(`/^paused by key at [0-9]$/.test(document.getElementById('timer-status').textContent)`));

  // window() (ADR 0022) on Javalin: the same executor, under the context path.
  await cdp("Browser.grantPermissions", { origin: new globalThis.URL(URL).origin, permissions: ["geolocation"] });
  await cdp("Emulation.setGeolocationOverride", { latitude: 47.5, longitude: 8.5, accuracy: 10 });
  await js(`document.getElementById('api-store').click(); true`);
  check("window() calls run in order on Javalin",
    await until(`document.getElementById('api-stored').textContent === 'stored: kept in localStorage'`));
  await js(`document.getElementById('api-focus').click(); true`);
  check("a path through getElementById reaches focus()", await until(`document.activeElement?.id === 'api-input'`));
  await js(`document.getElementById('api-where').click(); true`);
  check("geolocation completes with its snapshot", await until(`document.getElementById('api-place').textContent
    === 'place: 47.5, 8.5'`));
  await js(`document.getElementById('api-missing').click(); true`);
  check("a failing call is a BrowserException", await until(`document.getElementById('api-failure').textContent
    === 'failure: TypeError'`));

  // Explicit browser-distribution URLs are static files Javalin serves from the mvnpm jars.
  check("classic scripts load under the context path without an import map", await js(`
    !document.querySelector('script[type=importmap]') && !!window.Chart && !!window.Quill
    && !!document.querySelector('script[src="/counter-javalin/_static/chart.js/4.5.1/dist/chart.umd.js"]')`));
  const sales = `document.getElementById('sales')`;
  check("Chart.js loads under the context path and draws", await until(`${sales}?.querySelector('canvas')?.width > 0
    && ${sales}.dataset.total === '60'`, 8000));
  await js(`${sales}.querySelector('.sales-bump').click(); true`);
  check("the server legend's click updates the chart", await until(`${sales}.dataset.total === '70'`));
  const editor = `document.getElementById('editor')`;
  check("Quill and its stylesheet load under the context path", await until(`!!${editor}?.querySelector('.ql-editor')
    && getComputedStyle(${editor}.querySelector('.ql-toolbar')).borderTopStyle === 'solid'`, 8000));
  await js(`const area = ${editor}.querySelector('.ql-editor'); area.focus();
    const selection = getSelection(); selection.selectAllChildren(area); selection.collapseToEnd(); true`);
  await cdp("Input.insertText", { text: " TODO" });
  check("typing reaches Java, whose validation re-renders inside Quill",
    await until(`${editor}.querySelector('.editor-problems')?.textContent === 'remove the TODO'`));
});
