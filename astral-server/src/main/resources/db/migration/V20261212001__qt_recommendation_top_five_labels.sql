UPDATE qt_rec_rule
SET version = version + 1, update_time = CURRENT_TIMESTAMP
WHERE rule_key = 'active';
