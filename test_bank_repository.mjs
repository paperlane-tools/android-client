#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import { Worker } from "node:worker_threads";

const sourcePath = new URL("./app/src/main/java/com/yzj/client/SqliteBankRepository.kt", import.meta.url);
const source = fs.readFileSync(sourcePath, "utf8");
const schema = [];
const execRe = /execSQL\(\s*((?:"""[\s\S]*?""")|(?:"(?:[^"\\]|\\.)*"))(?:\.trimIndent\(\))?\s*\)/g;
for (const match of source.matchAll(execRe)) {
  const raw = match[1];
  const sql = raw.startsWith('"""')
    ? raw.slice(3, -3).replace(/^\s*\n/, "").replace(/\n\s*$/, "").replace(/^\s{12}/gm, "")
    : JSON.parse(raw);
  if (/^\s*CREATE\s+(?:TABLE|INDEX)/i.test(sql)) schema.push(sql);
}

assert.ok(schema.some((sql) => /CREATE TABLE bank_entries/i.test(sql)));
assert.ok(schema.some((sql) => /CREATE TABLE bank_aliases/i.test(sql)));
for (const index of [
  "idx_bank_entries_key",
  "idx_bank_entries_updated_at",
  "idx_bank_aliases_alias_key",
  "idx_bank_aliases_question_no",
  "idx_bank_aliases_image_hash",
]) {
  assert.ok(schema.some((sql) => sql.includes(index)), `missing ${index}`);
}
assert.match(source, /setWriteAheadLoggingEnabled\(true\)/);
assert.match(source, /PRAGMA busy_timeout/);
assert.match(source, /beginTransaction\(\)/);

const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), "yzj-bank-test-"));
const dbPath = path.join(tempDir, "bank.sqlite");
const timings = {};
try {
  const t0 = performance.now();
  const db = new DatabaseSync(dbPath);
  db.exec("PRAGMA journal_mode=WAL; PRAGMA busy_timeout=10000; PRAGMA foreign_keys=ON;");
  schema.forEach((sql) => db.exec(sql));

  const insert = db.prepare(`
    INSERT INTO bank_entries
      (key,answer,question,type,subject,class_name,student_no,student_name,source,created_at,updated_at,extra_json)
    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
  `);
  const alias = db.prepare(`
    INSERT INTO bank_aliases(alias_key,entry_id,alias_type,image_hash,question_no)
    VALUES (?,?,?,?,?)
  `);
  db.exec("BEGIN IMMEDIATE");
  const first = 6000;
  for (let i = 0; i < first; i += 1) {
    const result = insert.run(`q${i}`, "A", "", null, "", "", "", "", "bulk",
      1700000000000 + i, 1700000000000 + i, "{}");
    alias.run(`q${i}`, result.lastInsertRowid, "q", "", null);
  }
  db.exec("COMMIT");
  timings.msTo6000 = Math.round(performance.now() - t0);
  const t20000 = performance.now();
  assert.equal(db.prepare("SELECT COUNT(*) n FROM bank_entries").get().n, 6000);

  db.exec("BEGIN IMMEDIATE");
  for (let i = first; i < 20000; i += 1) {
    const result = insert.run(`q${i}`, "B", "", null, "", "", "", "", "bulk",
      1700000000000 + i, 1700000000000 + i, "{}");
    alias.run(`q${i}`, result.lastInsertRowid, "q", "", null);
  }
  const image = insert.run("d0123456789abcdee@7", "C", "", null, "", "", "", "", "image",
    1700000020000, 1700000020000, "{}");
  alias.run("d0123456789abcdee@7", image.lastInsertRowid, "d", "0123456789abcdee", 7);
  db.exec("COMMIT");
  timings.msAdd14000 = Math.round(performance.now() - t20000);
  assert.equal(db.prepare("SELECT COUNT(*) n FROM bank_entries").get().n, 20001);

  const tLookup = performance.now();
  const exact = db.prepare(`
    SELECT e.answer FROM bank_entries e
    JOIN bank_aliases a ON a.entry_id=e.id
    WHERE a.alias_key=? LIMIT 1
  `).get("q19999");
  timings.msExactLookup = Number((performance.now() - tLookup).toFixed(3));
  assert.equal(exact.answer, "B");
  const tImage = performance.now();
  const candidates = db.prepare(`
    SELECT a.alias_key FROM bank_aliases a
    WHERE a.question_no=? AND a.alias_type='d' AND a.image_hash LIKE ?
  `).all(7, "01%");
  timings.msImageCandidates = Number((performance.now() - tImage).toFixed(3));
  assert.equal(candidates[0].alias_key, "d0123456789abcdee@7");

  const upsert = db.prepare(`
    INSERT INTO bank_entries
      (key,answer,question,type,subject,class_name,student_no,student_name,source,created_at,updated_at,extra_json)
    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
    ON CONFLICT(key) DO UPDATE SET
      answer=excluded.answer,
      updated_at=excluded.updated_at
    WHERE excluded.updated_at >= bank_entries.updated_at
  `);
  db.close();

  const workers = Array.from({ length: 6 }, (_, index) => new Worker(
    new URL("./test_bank_repository_worker.mjs", import.meta.url),
    { workerData: { dbPath, worker: index } }
  ));
  await Promise.all(workers.map((worker) => new Promise((resolve, reject) => {
    worker.once("error", reject);
    worker.once("exit", (code) => code === 0 ? resolve() : reject(new Error(`worker exit ${code}`)));
  })));

  const verify = new DatabaseSync(dbPath);
  verify.exec("PRAGMA busy_timeout=10000;");
  const row = verify.prepare("SELECT COUNT(*) n, MAX(answer) answer FROM bank_entries WHERE key='qCONCURRENT'").get();
  assert.equal(row.n, 1, "concurrent instances must keep one row per question");
  assert.match(row.answer, /^[A-F]$/);
  assert.equal(verify.prepare("PRAGMA journal_mode").get().journal_mode, "wal");
  verify.close();

  console.log("Android SQLite bank repository: PASS");
  console.log(JSON.stringify({ rows: 20001, concurrentWorkers: 6, wal: true, ...timings }));
} finally {
  const resolved = path.resolve(tempDir);
  if (resolved.startsWith(path.resolve(os.tmpdir()) + path.sep)) {
    try {
      fs.rmSync(resolved, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
    } catch {
      // Windows can release a SQLite worker handle a few milliseconds after
      // the worker exits. The path is an exact mkdtemp directory under tmp.
    }
  }
}
