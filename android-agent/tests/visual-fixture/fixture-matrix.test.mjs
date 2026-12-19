import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
const m = JSON.parse(readFileSync(new URL("./fixture-cases.json", import.meta.url), "utf8"));
assert.equal(m.schema_version, 1);
assert.equal(m.scope, "synthetic-fixture-only");
assert.deepEqual(m.ui_locales, ["en", "ar"]);
assert.deepEqual(m.request_locales, ["en", "ar"]);
assert.equal(m.cases.length, 5);
assert.equal(new Set(m.cases.map(c => c.id)).size, 5);
const matrix = [];
for (const c of m.cases) {
  assert.deepEqual(Object.keys(c.queries).sort(), ["ar", "en"]);
  assert.match(c.queries.ar, /\p{Script=Arabic}/u);
  assert.doesNotMatch(c.queries.en, /\p{Script=Arabic}/u);
  assert.match(c.queries.en, /[A-Za-z]/);
  assert.equal(c.track, c.expected.kind === "two-step" ? "planning" : "grounding");
  if (c.expected.kind === "target") assert.match(c.expected.fixture_control, /^[a-z-]+$/);
  if (c.expected.kind === "two-step") {
    assert.deepEqual(c.expected.state, ["home", "details", "details-confirmed"]);
    assert.equal(c.expected.require_exact_observed_token, true);
  }
  for (const ui of m.ui_locales) for (const language of m.request_locales) {
    const request = c.queries[language];
    // The request payload is deliberately built from a whitelist; it holds no oracle or token.
    const input = {ui, language, request};
    assert.doesNotMatch(JSON.stringify(input), /FIX-\d+|fixture_control|details-confirmed/);
    matrix.push({id: c.id, input, oracle: c.expected});
  }
}
assert.equal(matrix.length, 20);
assert.equal(new Set(matrix.map(({id, input}) => [id, input.ui, input.language].join("/"))).size, 20);
assert.equal(matrix.filter(row => row.oracle.kind === "abstain").length, 4);
assert.equal(matrix.filter(row => row.oracle.kind === "two-step").length, 4);
console.log("20 bilingual fixture matrix rows validated (metadata only)");
