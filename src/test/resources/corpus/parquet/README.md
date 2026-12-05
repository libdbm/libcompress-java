# Parquet benchmark corpus

Real-world Apache Parquet v1 files recompressed across all five codecs (`SNAPPY`, `LZ4_RAW`, `ZSTD` level 3, `GZIP`
level 6, `BROTLI` level 6) with 64 KB data pages and 15,000-row row groups, used by `ParquetBenchmark`:

| Dataset | Source | Shape | Uncompressed | Ratios |
|---|---|---|---|---|
| `dbpedia.*.parquet` | Tritempora DBpedia facts (`facts-00000000000000000000.parquet`) | 30,000 rows × 17 columns (`int64`, 7 `uuid`, binary RDF `value`, `parents`, `hash`, dict columns) | 3.99 MB | 1.39×–1.77× |
| `tps.*.parquet` | [Kaggle TPS Nov 2022 (`5000_predictions.parquet`)](https://www.kaggle.com/datasets/samuelcortinhas/tps-nov-22-dataset-in-parquet-format) | 30,000 rows × 12 `double` prediction columns (pandas schema metadata stripped) | 2.83 MB | 1.00×–1.27× |
