// Checks a list kept by key, each(items, key, row) (ADR 0036), in a real browser, against the running Spring demo's
// section 9 on /stores: run the demo jar on port 8089, then `node tools/keyed-check.mjs [url]`.
// Each row's element gets a mark only this script sets, and its field some typed text: a row that moves keeps both, so
// the page moved the very nodes it had, and ran no row; a resync or a row made anew would lose them.
import { openBrowser, sleep } from "./cdp.mjs";

const URL = (process.argv[2] || "http://localhost:8089/").replace(/\/?$/, "/") + "stores";
const { cdp, js, until, open, check, run } = await openBrowser();

const rows = `[...document.querySelectorAll('#keyed-rows .keyed-row')]`;
const texts = `${rows}.map(r => r.querySelector('.keyed-text').textContent)`;
const runs = `${rows}.map(r => Number(/ran (\\d+)/.exec(r.querySelector('.keyed-runs').textContent)[1]))`;
const marks = `${rows}.map(r => r.__mark || null)`;
const notes = `${rows}.map(r => r.querySelector('.keyed-note').value)`;
const click = (id) => js(`document.getElementById('${id}').click(); true`);
const state = async () => `${(await js(texts)).join(',')} | runs ${(await js(runs)).join(',')} | marks ${(await js(marks)).join(',')}`;

async function type(text) {
  for (const ch of text) {
    await cdp("Input.dispatchKeyEvent", { type: "keyDown", text: ch, key: ch });
    await cdp("Input.dispatchKeyEvent", { type: "keyUp", key: ch });
    await sleep(20);
  }
}

run(async () => {
  await open(URL);
  check("the list renders its rows", await until(`${texts}.join() === 'Alpha,Bravo,Charlie,Delta'`), await state());

  // Mark every row by its text, and type into Bravo's field, as a person would.
  await js(`${rows}.forEach(r => r.__mark = r.querySelector('.keyed-text').textContent); document.body.__page = 1; true`);
  const at = await js(`(() => { const f = ${rows}[1].querySelector('.keyed-note');
    f.scrollIntoView({ block: 'center' }); const r = f.getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2 }; })()`);
  await cdp("Input.dispatchMouseEvent", { type: "mousePressed", x: at.x, y: at.y, button: "left", clickCount: 1 });
  await cdp("Input.dispatchMouseEvent", { type: "mouseReleased", x: at.x, y: at.y, button: "left", clickCount: 1 });
  await type("b note");
  check("the field took what was typed", (await js(notes))[1] === "b note", (await js(notes)).join("|"));
  const ran = await js(runs);

  await click("keyed-reverse");
  check("a reverse moves the rows", await until(`${texts}.join() === 'Delta,Charlie,Bravo,Alpha'`), await state());
  check("each row is the element it was", (await js(marks)).join() === "Delta,Charlie,Bravo,Alpha", await state());
  check("and ran no row", (await js(runs)).join() === [...ran].reverse().join(), await state());
  check("typed text moves with its row", (await js(notes))[2] === "b note", (await js(notes)).join("|"));

  // Focus Bravo's field, then move the last row to the top: the field keeps focus and what was typed.
  await js(`${rows}[2].querySelector('.keyed-note').focus(); true`);
  await click("keyed-rotate");
  check("the last row goes to the top", await until(`${texts}.join() === 'Alpha,Delta,Charlie,Bravo'`), await state());
  check("still the same elements", (await js(marks)).join() === "Alpha,Delta,Charlie,Bravo", await state());
  check("the focused field kept focus", await js(`document.activeElement === ${rows}[3].querySelector('.keyed-note')`),
    await js(`document.activeElement && document.activeElement.outerHTML`));

  await click("keyed-add");
  check("a new row comes at the top", await until(`${texts}[0] === 'New 5' && ${texts}.length === 5`), await state());
  check("the rows that were there are untouched", (await js(marks)).slice(1).join() === "Alpha,Delta,Charlie,Bravo"
    && (await js(marks))[0] === null, await state());
  check("only the new row ran", (await js(runs))[0] === 1
    && (await js(runs)).slice(1).join() === [ran[0], ran[3], ran[2], ran[1]].join(), await state());

  await click("keyed-drop");
  check("dropping the first removes that row", await until(`${texts}.join() === 'Alpha,Delta,Charlie,Bravo'`), await state());
  check("and leaves the others as they were", (await js(marks)).join() === "Alpha,Delta,Charlie,Bravo", await state());

  const before = await js(runs);
  await click("keyed-edit");
  check("editing an entry changes its row", await until(`${texts}[1] === 'Delta!'`), await state());
  check("in place, the same element", (await js(marks))[1] === "Delta", await state());
  check("and runs that row alone", (await js(runs)).join() === before.map((n, i) => i === 1 ? n + 1 : n).join(),
    `${before} -> ${await js(runs)}`);

  check("typed text is still there after it all", (await js(notes))[3] === "b note", (await js(notes)).join("|"));
  check("the page was never replaced", await js(`document.body.__page === 1`), "a resync replaced the page");
});
