ALTER TABLE project ALTER COLUMN case_id DROP DEFAULT;
ALTER TABLE project ADD CONSTRAINT project_case_label_present
    CHECK (char_length(case_id) <= 80 AND case_id ~ U&'[^[:space:]\00a0\1680\2000-\200a\2028\2029\202f\205f\3000\feff]');
