/**
 * Fixture suite that runs a test without recording a CaseReport, so the
 * reporter must fail-closed instead of exiting green with no report files.
 */

import { expect, it } from "vitest";

it("runs without writing a case report", () => {
  expect(1 + 1).toBe(2);
});
