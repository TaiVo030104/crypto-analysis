"""
One-shot AI pipeline run, for schedulers such as GitHub Actions (see .github/workflows/ai-pipeline.yml).

Does in a single pass what the long-running processes do continuously:
  1. ensure the sentiment table/views exist in PostgreSQL (plain Postgres, no TimescaleDB needed)
  2. crawl new articles into MongoDB            (crawler.scheduler.CrawlScheduler)
  3. run NER + FinBERT on unanalyzed articles   (ai_worker.messaging.ArticleChangeStreamConsumer)

Run from the ai_engine directory:  python -m jobs.run_batch
"""
import pathlib
import sys
import time

import psycopg2

SQL_FILE = pathlib.Path(__file__).resolve().parent.parent / "ai_worker" / "postgres_sentiment_analysis.sql"


def ensure_schema():
    from ai_worker.config import EnvironmentConfig

    with psycopg2.connect(EnvironmentConfig.POSTGRESQL_DB_URI) as conn, conn.cursor() as cur:
        cur.execute(SQL_FILE.read_text(encoding="utf-8"))
    print("✅ Sentiment schema ready")


def crawl():
    from crawler.worker.coindesk_btc_crawler import CoinDeskBTCCrawler

    articles = CoinDeskBTCCrawler().crawl() or []
    print(f"✅ Crawled {len(articles)} new article(s)")


def analyze():
    # Importing loads the NER + FinBERT models
    from ai_worker.messaging.ArticleChangeStreamConsumer import ArticleChangeStreamConsumer

    count = ArticleChangeStreamConsumer().process_pending()
    print(f"✅ Analyzed {count} article(s)")


def main():
    started = time.time()
    failed = []
    for name, step in (("schema", ensure_schema), ("crawl", crawl), ("analyze", analyze)):
        print(f"\n===== {name} =====")
        try:
            step()
        except Exception as e:  # keep going: analysis can still run if the crawl fails
            print(f"❌ Step '{name}' failed: {e}")
            failed.append(name)
    print(f"\nFinished in {time.time() - started:.0f}s")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
