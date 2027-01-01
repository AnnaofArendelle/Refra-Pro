# Refra Pro compression engine

Vendored from `imabhinavdev/photo-compressor` **v1.0.7** (Apache-2.0).

- Image engine: `app.photocompressor.engine.android.DefaultCompressionEngine`
- Video engine: `app.photocompressor.engine.video.TransformerVideoEngine`
- Source: https://github.com/imabhinavdev/photo-compressor/tree/v1.0.7

The upstream package names are intentionally retained so future engine updates can be
diffed against the pinned tag. Refra Pro's own storage, safety, and UI code lives in
`:pro:app` under `dev.refrapro.*`.

The vendored set is limited to `engine/**`, the model contracts it imports, and
`StorageRules`/`AndroidStorageSpace`/`StorageSpace`/`OutOfSpace`. Photo Compressor's
application UI, jobs, updater, notifications, and SAF replacement code are excluded.
