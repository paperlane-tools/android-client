#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const shim = fs.readFileSync(new URL("./app/src/main/assets/shim.js", import.meta.url), "utf8");
const calls = [];
const window = {
  addEventListener() {},
  YzjNative: {
    xhr(id, method, url) {
      calls.push({ kind: "text", id, method, url });
    },
    xhrBinary(id, method, url) {
      calls.push({ kind: "binary", id, method, url });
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
console.log("shim binary image bridge: PASS");
