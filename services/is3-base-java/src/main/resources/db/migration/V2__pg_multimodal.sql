CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS timescaledb;
CREATE EXTENSION IF NOT EXISTS age;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

LOAD 'age';
SET LOCAL search_path = ag_catalog, "$user", public;
SELECT ag_catalog.create_graph('is3_disaster_graph');

ALTER TABLE public.observation
    ALTER COLUMN sampled_at TYPE TIMESTAMPTZ USING sampled_at::TIMESTAMPTZ,
    ALTER COLUMN received_at TYPE TIMESTAMPTZ USING received_at::TIMESTAMPTZ;

SELECT public.create_hypertable('public.observation', public.by_range('sampled_at'), if_not_exists => TRUE);
