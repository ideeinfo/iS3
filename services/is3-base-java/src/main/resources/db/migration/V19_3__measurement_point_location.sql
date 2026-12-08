CREATE TABLE measurement_point_location (
    project_id TEXT NOT NULL,
    point_id TEXT NOT NULL,
    bim_element_id TEXT,
    coordinate_json TEXT NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    PRIMARY KEY (project_id, point_id),
    FOREIGN KEY (project_id, point_id) REFERENCES facility(project_id, object_id)
);
