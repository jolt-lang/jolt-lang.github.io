# [jolt-lang.net](https://jolt-lang.net/)

Website and documentation for [Jolt](https://github.com/jolt-lang/jolt), a
Clojure implementation on Chez Scheme. A small Jolt static-site generator
builds the site into `docs/`, which GitHub Pages serves. Markdown is rendered
with [jotdown](https://github.com/jlt-commons/jotdown), templates with Selmer,
HTML is parsed with [buzz-parse](https://github.com/jlt-commons/buzz-parse)
for the table of contents and search index, and the preview server uses
[plumeria](https://github.com/jlt-commons/plumeria).

## Build

```bash
jolt -M:test          # run the unit tests
jolt run build        # generate the site into docs/
jolt run serve        # build + serve at http://localhost:3000
jolt run serve 8080   # serve on a different port
```

Dependencies are pinned in `deps.edn`.

The API reference is generated from `jolt-api.edn`, a manifest published with
each Jolt release. `JOLT_API_MANIFEST` names the one to use, as a path or a
URL. When it is unset the build downloads the latest stable release's copy.

```bash
JOLT_API_MANIFEST=/path/to/jolt-api.edn jolt run serve
jolt run check-api /path/to/jolt-api.edn   # validate only, exits 1 if invalid
```

## Layout

```
resources/
  templates/      Selmer templates (base, home, docs, 404)
  md/             documentation pages, one Markdown file each
  docpages.edn    doc registry: [filename title type], also drives the nav
  static/         css, js, img — copied verbatim into docs/
src/site/         the generator (core.clj builds, util.clj renders Markdown +
                  TOC, search.clj builds the index, llms.clj builds the
                  machine-readable docs, api.clj validates the manifest,
                  api_render.clj renders the API reference)
```

To add a documentation page, drop a Markdown file in `resources/md/` and add a
row to `resources/docpages.edn`. The landing page lives in
`resources/templates/home.html`; shared styling is in
`resources/static/css/screen.css`.

## Publishing

`.github/workflows/deploy.yml` runs daily, on every push to `main` and on
manual dispatch. It tests, downloads and validates `jolt-api.edn` from the
latest stable Jolt release, builds the site and commits the regenerated
`docs/`. GitHub Pages is configured to serve from the `main` branch `/docs`
folder.

The workflow fails if the latest stable release has no `jolt-api.edn`, so it
can only go on `main` once such a release exists. Don't commit `docs/` built
from a local or nightly manifest: Pages serves whatever is checked in.
