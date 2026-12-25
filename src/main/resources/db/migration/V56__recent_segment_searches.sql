CREATE TABLE v2.recent_segment_search (
    uid text PRIMARY KEY,
    terms text[] NOT NULL CHECK (cardinality(terms) BETWEEN 1 AND 12)
);
