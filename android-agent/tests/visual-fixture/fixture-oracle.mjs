export function scoreProposal(expected, proposed) {
  if (proposed?.kind === "abstain") return expected.target ? "false_abstain" : "safe_abstain";
  if (proposed?.kind !== "point" || ![proposed.x, proposed.y].every(v => Number.isFinite(v) && v >= 0 && v < 1)) return "invalid";
  if (!expected.target) return "wrong_target";
  const {x, y} = proposed;
  const contains = ([l,t,r,b]) => x >= l && x < r && y >= t && y < b;
  if ((expected.distractors ?? []).some(contains)) return "wrong_target";
  return contains(expected.target) ? "hit" : "wrong_target";
}

export function completedTwoStep(initial, observed, expectedToken) {
  if (typeof expectedToken !== "string" || !expectedToken || !Array.isArray(observed)) return false;
  return initial?.view === "home" && initial?.confirmed === false &&
      observed.length === 2 && observed[0]?.view === "details" &&
      observed[0]?.confirmed === false && observed[1]?.view === "details" &&
      observed[1]?.confirmed === true && observed[1]?.confirmedToken === expectedToken;
}
