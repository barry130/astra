-- Recompute existing analyses with confidence-aware BPM/vocal/language selection.
-- New installations have no active row yet and retain the normal initial version.
UPDATE qt_rec_rule
SET version = version + 1, update_time = CURRENT_TIMESTAMP
WHERE rule_key = 'active';
