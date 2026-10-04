-- Seed reward rules: "rules are config, not deploys" (ADR-09) starts at the
-- infrastructure level - these ship as data via migration, not as Java code.
-- Matches the blueprint's own rule-schema example (section 4, ADR-09).

INSERT INTO reward_rules (rule_id, version, priority, stacking, conditions, action, cap, effective_from, effective_to, active)
VALUES (
    'travel-5x', 1, 100, 'EXCLUSIVE',
    '[{"field":"category","op":"IN","value":["AIRLINE","HOTEL"]},{"field":"amount_paise","op":"GTE","value":10000}]',
    '{"type":"RATE_BPS","value":500}',
    '{"period":"MONTH","max_coins":2000}',
    '2026-01-01T00:00:00Z', NULL, TRUE
);

INSERT INTO reward_rules (rule_id, version, priority, stacking, conditions, action, cap, effective_from, effective_to, active)
VALUES (
    'base-1x', 1, 10, 'ADDITIVE',
    '[{"field":"amount_paise","op":"GTE","value":1}]',
    '{"type":"RATE_BPS","value":100}',
    NULL,
    '2026-01-01T00:00:00Z', NULL, TRUE
);

INSERT INTO reward_rules (rule_id, version, priority, stacking, conditions, action, cap, effective_from, effective_to, active)
VALUES (
    'welcome-bonus', 1, 50, 'ADDITIVE',
    '[{"field":"category","op":"EQ","value":"DINING"}]',
    '{"type":"FLAT_COINS","value":100}',
    '{"period":"MONTH","max_coins":100}',
    '2026-01-01T00:00:00Z', '2026-12-31T23:59:59Z', TRUE
);
