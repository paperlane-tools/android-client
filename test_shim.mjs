#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const shim = fs.readFileSync(new URL("./app/src/main/assets/shim.js", import.meta.url), "utf8");
const calls = [];
const bank = new Map();
const window = {
  addEventListener() {},
  YzjNative: {
    xhr(id, method, url) {
      calls.push({ kind: "text", id, method, url });
    },
    xhrBinary(id, method, url) {
      calls.push({ kind: "binary", id, method, url });
    },
    bankPut(entryJson) {
      const entry = JSON.parse(entryJson);
      bank.set(entry.key, entry);
      return true;
    },
    bankLookup(keysJson, imageHash, questionNo) {
      for (const key of JSON.parse(keysJson)) {
        if (bank.has(key)) {
          return JSON.stringify({ matchedKey: key, entry: bank.get(key) });
        }
      }
      return null;
    },
    bankDelete(key) {
      return bank.delete(key);
    },
    bankCount() {
      return bank.size;
    },
    bankExport() {
      return JSON.stringify({ entries: [...bank.values()], notes: [] });
    },
    bankMerge() {
      return JSON.stringify({ incoming: 0, added: 0, updated: 0, unchanged: 0, finalCount: bank.size });
    },
    bankStats() {
      return JSON.stringify({ total: bank.size });
    },
    bankRecent(limit) {
      return JSON.stringify([...bank.values()].slice(0, limit));
    },
    bankPutNotes() {
      return 0;
    },
    bankClear() {
      bank.clear();
      return true;
    },
  },
};
const document = { addEventListener() {} };
const context = vm.createContext({
  window,
  document,
  Blob,
  Uint8Array,
  atob,
  setTimeout,
  JSON,
  String,
  Number,
  Error,
  RegExp,
});
vm.runInContext(shim, context);

const response = new Promise((resolve, reject) => {
  window.GM_xmlhttpRequest({
    method: "GET",
    url: "https://example.test/question.png",
    responseType: "blob",
    onload: resolve,
    onerror: reject,
  });
});

assert.equal(calls.length, 1);
assert.equal(calls[0].kind, "binary", "blob requests must use the native binary bridge");
const bytes = Buffer.from("PNGDATA");
window.__yzjXhrBinaryDone(
  calls[0].id,
  200,
  bytes.toString("base64"),
  "image/png",
  JSON.stringify({ "Content-Type": "image/png" })
);

const result = await response;
assert.equal(result.status, 200);
assert.ok(result.response instanceof Blob);
assert.equal(result.response.type, "image/png");
assert.equal(await result.response.text(), "PNGDATA");

assert.ok(window.YzjBank, "native bank repository must be exposed");
assert.equal(window.YzjBank.storage, "sqlite");
assert.equal(window.YzjBank.put({ key: "qTEST", answer: "A" }), true);
assert.equal(window.YzjBank.count(), 1);
assert.equal(window.YzjBank.lookup(["qTEST"], "", 0).a, "A");
assert.equal(window.YzjBank.exportAll()[0].key, "qTEST");
assert.equal(window.YzjBank.delete("qTEST"), true);
assert.equal(window.YzjBank.count(), 0);
console.log("shim binary image + SQLite bank bridge: PASS");
