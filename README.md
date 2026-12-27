# [jolt-lang.net](https://jolt-lang.net/)

Website and documentation for [Jolt](https://github.com/jolt-lang/jolt), a
Clojure implementation on Chez Scheme. A small Clojure static-site generator
(Selmer templates + markdown-clj) builds the site into `docs/`, which GitHub
Pages serves.

## Build

```bash
lein run build        # generate the site into docs/
lein run              # build + serve at http://localhost:3000
lein run 8080         # serve on a different port
```

The API reference reads `JOLT_API_MANIFEST` as either a local path or a URL. If
it is unset, the build uses the latest stable release's `jolt-api.edn` asset.

```bash
JOLT_API_MANIFEST=/path/to/jolt-api.edn lein run 8080
JOLT_API_MANIFEST=https://example.com/jolt-api.edn lein run build
```

## Layout

```
resources/
  templates/      Selmer templates (base, home, docs, 404)
  md/             documentation pages, one Markdown file each
  docpages.edn    doc registry: [filename title type], also drives the nav
  static/         css, js, img — copied verbatim into docs/
src/site/         the generator (core.clj builds, util.clj parses Markdown + TOC)
```

To add a documentation page, drop a Markdown file in `resources/md/` and add a
row to `resources/docpages.edn`. The landing page lives in
`resources/templates/home.html`; shared styling is in
`resources/static/css/screen.css`.

## Publishing

`.github/workflows/deploy.yml` runs daily, on every push to `main`, and on
manual dispatch. It downloads `jolt-api.edn` from the latest stable Jolt release,
validates the manifest, builds the site, and commits the regenerated `docs/`.
GitHub Pages is configured to serve from the `main` branch `/docs` folder.

Keep the deployment workflow on the release-gated branch and merge or enable it
on `main` only after the first stable release containing `jolt-api.edn` exists.
Pages-bound API pages, narrative HTML, search JSON, and `llms` output are
generated only by that workflow after the stable manifest downloads and passes
`check-api`. A capable stable release is required so development-only runtime
inventory and unstable identities cannot become the public reference.

Until then, preview with a local or nightly manifest, then restore `docs/` to
its committed state. Do not commit preview output from a dirty, nightly, or
development manifest: checked-in output can reach Pages independently of a
failed validation or deployment workflow. The download uses `curl -fL`, so a
missing release asset fails the job before build or deployment instead of
publishing stale pages.
