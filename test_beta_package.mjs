#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs";

const read = (relative) => fs.readFileSync(new URL(relative, import.meta.url), "utf8");
const build = read("./app/build.gradle");
const main = read("./app/src/main/java/com/yzj/client/MainActivity.kt");
const activity = read("./app/src/main/java/com/yzj/client/AccountActivity.kt");
const workflow = read("./.github/workflows/beta.yml");
const script = read("./app/src/main/assets/yzj-quiz.user.js");

assert.match(build, /versionCode\s+20002\b/);
assert.match(build, /versionName\s+"2\.0-beta\.2"/);
assert.match(build, /beta\s*\{[\s\S]*?applicationIdSuffix\s+"\.beta"/);
assert.match(main, /packageManager\.getPackageInfo\(packageName, 0\)\.versionName/);
assert.match(workflow, /gradle assembleBeta --no-daemon/);
assert.match(workflow, /com\.yzj\.client\.beta/);
assert.doesNotMatch(activity, /readAsset\("yzj-mat\.user\.js"\)/);

assert.match(script, /\/\/ @version\s+2\.0\b/);
assert.match(script, /const YZJ_VERSION = "2\.0"/);
assert.match(script, /data-act="unit-eval"/);
assert.match(script, /data-act="materials"/);
assert.match(script, /const MaterialsModule =/);
assert.match(script, /window\.__yzjMat =/);
assert.doesNotMatch(script, /const BANK_MAX = 5000;/);

console.log("Android V2.0 beta packaging contract: PASS");
