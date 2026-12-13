# ADR-09 Rules engine: rules as rows, a small evaluator in our own code

**Decision:** Earn rules are rows in `reward_rules`, each with:
- priority and an effective window;
- JSONB conditions (field, operator, value);
- an action (rate in bps or a fixed bonus);
- an optional cap (period, max coins);
- a stacking mode, EXCLUSIVE or ADDITIVE.

`RuleEngine` filters the active rules by window and conditions (Strategy: one `ConditionEvaluator` per operator) and resolves stacking: the highest-priority EXCLUSIVE rule wins alone, while ADDITIVE rules sum. It then applies each cap atomically in `reward_cap_usage` (`UPDATE ... SET used = used + :n WHERE used + :n <= :max`, with a partial grant near the cap). The result is an `EarnDecision` listing which rule produced how many coins, stored in `earn_decisions` for explainability. Seed rules: travel-5x, base-1x and welcome-bonus (V003).

**Deviation:** rules are cached by `RuleCache` and loaded at startup. Nothing calls `refresh()` yet: there is no rule-admin endpoint and no scheduled reload, so **a rule change needs a restart**. Rule windows are judged by processing time (the injected Clock), not by the event's `occurred_at`.

**Chosen over:**
- Drools: powerful, but heavy and hard to defend in depth.
- SpEL stored in the database: an injection risk from stored expressions.
- Hard-coded if/else: every new promotion becomes a deploy.

**When the alternative wins:** large rule sets maintained by business users with complex chaining or inference (Drools, a DMN engine). A product that already has a feature-flag or experimentation platform able to express the rules.

See docs/notes/rule-engine.md.
