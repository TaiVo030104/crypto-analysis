-- Plain-PostgreSQL version of ai_engine/ai_worker/timescaledb_sentiment_analysis.sql
-- (for hosted Postgres without TimescaleDB, e.g. Supabase). Idempotent: safe to run repeatedly.

CREATE TABLE IF NOT EXISTS sentiment_analysis (
    article_id VARCHAR(50),
    target_entity VARCHAR(10),
    sentiment_score FLOAT,
    sentiment_label VARCHAR(10),
    analyzed_at TIMESTAMPTZ NOT NULL,
    weight FLOAT,
    confident_score FLOAT
);

CREATE INDEX IF NOT EXISTS idx_sentiment_entity_time
    ON sentiment_analysis (target_entity, analyzed_at DESC);

-- Retention: keep 7 days (same as the Timescale policy)
DELETE FROM sentiment_analysis WHERE analyzed_at < NOW() - INTERVAL '7 days';

-- Regular views replace the Timescale continuous aggregates (same names/columns)
CREATE OR REPLACE VIEW sentiment_analysis_by_status_1h AS
SELECT
  date_trunc('hour', analyzed_at) AS bucket,
  target_entity,
  sentiment_label,
  COUNT(*) AS total
FROM sentiment_analysis
GROUP BY 1, 2, 3;

CREATE OR REPLACE VIEW sentiment_hourly_metrics AS
SELECT
  date_trunc('hour', analyzed_at) AS bucket,
  target_entity,
  SUM(sentiment_score * weight) / NULLIF(SUM(weight), 0) AS weighted_avg_sentiment,
  COUNT(*) AS article_count,
  SUM(weight) AS total_weight
FROM sentiment_analysis
GROUP BY 1, 2;
