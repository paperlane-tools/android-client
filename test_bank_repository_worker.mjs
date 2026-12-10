import { DatabaseSync } from "node:sqlite";
import { parentPort, workerData } from "node:worker_threads";

const db = new DatabaseSync(workerData.dbPath);
db.exec("PRAGMA busy_timeout=10000; PRAGMA foreign_keys=ON;");
const upsert = db.prepare(`
  INSERT INTO bank_entries
    (key,answer,question,type,subject,class_name,student_no,student_name,source,created_at,updated_at,extra_json)
  VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
  ON CONFLICT(key) DO UPDATE SET
    answer=excluded.answer,
    updated_at=excluded.updated_at
  WHERE excluded.updated_at >= bank_entries.updated_at
`);
for (let i = 0; i < 25; i += 1) {
  const answer = String.fromCharCode(65 + ((workerData.worker + i) % 6));
  const at = 1700100000000 + i * 10 + workerData.worker;
  db.exec("BEGIN IMMEDIATE");
  try {
    upsert.run("qCONCURRENT", answer, "", null, "", "", "", "", "worker", at, at, "{}");
    db.exec("COMMIT");
  } catch (e) {
    db.exec("ROLLBACK");
    throw e;
  }
}
db.close();
parentPort?.postMessage("done");
