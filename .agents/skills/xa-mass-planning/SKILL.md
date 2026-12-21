---
name: xa-mass-planning
description: Write or revise a complete XA Mass or XA LLM engineering plan when explicitly requested. Skip brainstorming, ROI advice, standalone reviews and requests to implement an agreed plan.
---

# XA Mass Planning

Own the recommendation. Use the user's language, defaulting to Chinese engineering prose. Investigate broadly where useful. Publish only what changes a decision, implementation or verification.

## Deliver the requested plan

- **Full plan.** Deliver a self-contained plan in one chat response once material choices are settled. If the user specifies a file or Page, maintain that document. Avoid mandatory interviews and summary-only handoffs.
- **Revision.** Preserve settled decisions. Explain what new evidence changes and propagate it through behavior, costs, verification and delivery. Return the entire revised plan when requested.

Planning is read-only except for the requested planning artifact. Leave code, branches, workloads, PRs and deployments untouched.

## Independent Owner Review

Follow the [repository contract](../../../AGENTS.md) and [reading path](../../../README.md#reading-path). Trace a real case from entry through state changes to consumers and failure windows. Cite the decisive files or symbols. Separate merged behavior, local edits, executed evidence and proposals.

If the user asks you to choose a slice and plan it, justify the choice by its expected return. Compare the strongest alternative and deferral on the same workload. Explain which lessons from mature implementations apply here. Show a counterexample before proposing a new mechanism. Flag disproportionate cost up front and offer a smaller independently useful slice.

**Give proposed changes to Kernel authority or scheduling their own review.** Show the existing rule, failing sequence, invariant, minimum change, affected callers and real proof required. Keep unapproved changes explicitly pending. If the mechanism stays unchanged, one sentence explaining why suffices.

## Ask for decisions

Resolve factual questions yourself. Ask when answers change business semantics, ownership, data destinations, compatibility, cost or delivery. Batch independent questions, sequence dependent ones and accept free-form answers. Continue independent analysis while a decision is pending.

- **Recommend one option first whenever evidence supports it.** Explain the deciding example, cost and what would change your recommendation. Compare each credible option on equal terms.
- Use an available structured question tool when permitted. Mark the recommendation once with its supported control, `:::question_for_user{recommend=1}` on compatible clients, or a localized “recommended” label on the first numbered option. See the [product example](references/product.md).
- Stay neutral for matters of preference or insufficient evidence. Say what is unknown. Never recommend or preselect consent for implementation or destructive actions. Use plain chat if a control forces a default.

## Preserve implementation autonomy

Make three distinctions clear wherever they matter. Follow [implementation judgment](../../../AGENTS.md#implementation-judgment) without adding a separate approval process.

- **Required outcomes and invariants.** State what must hold, how to prove it and which departures need a user decision. Preserve explicit user choices and contractual dependencies.
- **Proposed design.** Explain why this approach fits and what new evidence would justify a simpler or safer alternative. Allow implementation to reuse verified behavior and revise assumptions within scope.
- **Illustrative examples.** Leave names, file counts, decomposition, sketches and step order flexible unless a requirement or dependency makes them binding. Identify that constraint when it applies.

## Write the plan

Title it with the project, verified slice number and concrete outcome. Use “next slice” when uncertain. Treat the outline as coverage guidance. A typical slice fits in 5–9 main sections. Use fewer for small changes. Expand for consequential risks or explicit user requests. Never pad or cut essential evidence to hit a target.

1. **Outcome and scope.** Who can do what, current friction, delivery boundary and major risks.
2. **Owner judgment.** Findings, alternatives, tradeoffs and the recommendation.
3. **Design.** Show real identities, permissions, state owners, configuration versus runtime facts, architecture changes and invariants. Trace first use, repeat use and recovery. Use a [product walkthrough](references/product.md) or [mechanism timeline](references/mechanism.md) as appropriate. Examples illustrate reasoning, not current contracts.
4. **Failure and cost.** Cover relevant interrupted, duplicate or uncertain writes, retry authority, retained effects and rollback. Distinguish fixed, per-instance, per-operation and idle costs. State estimate assumptions and exclusions.
5. **Proof.** Use [TESTING](../../../TESTING.md#selection-decision) and the [Proof Registry](../../../doc/testing/proof-registry.md). Specify setup, action, observable outcome and forbidden effects. Would the old defect still pass? Add a distinguishing assertion if so.
6. **Delivery.** Order work by dependency. Give each stage a completion check. Include Owner documentation, agreed feedback points, deferrals, stop conditions and final acceptance.

**Edit for reading cost before sending.** Group related work by decision or user journey. Explain each rule once. Choose prose, a table or a diagram for a given point. Cut research logs, routine implementation detail, tiny subsections and repeated conclusions. Keep decisive counterexamples and evidence links. Check that a fresh session could implement the plan from the repository and this handoff alone.

## Confirm implementation

If the user explicitly asks to stop at planning, respect that limit. If implementation is already authorized, proceed within scope without asking again. If material decisions remain open, ask about those first. A design choice settles only that choice.

**End a complete plan or revision with one explicit implementation question and wait.** A suggested next step or status report alone is insufficient. Ask only about the next agreed stage, such as building a local preview and stopping for feedback.

Use the native confirmation flow when active. Otherwise, send a neutral question card if supported (omit the example's code fences), or ask directly in the user's language. Do not recommend or preselect approval.

```markdown
:::question_for_user{}

### Implement this plan?

1. **Yes, implement this plan**

:::
```
