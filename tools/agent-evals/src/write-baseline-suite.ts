/**
 * 把 `selectBaselineCases({ includeMcp: true })` 写成 `cases/baseline.suite.json`。
 * TypeScript 字面量是唯一维护源；JSON 只是生成快照，避免两份手改漂移。
 */
import { writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { baselineSuiteDocument } from "./cases.ts";

const dest = join(dirname(fileURLToPath(import.meta.url)), "../cases/baseline.suite.json");
writeFileSync(dest, `${JSON.stringify(baselineSuiteDocument(), null, 2)}\n`);
console.log(`wrote ${dest}`);
