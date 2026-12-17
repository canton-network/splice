This action computes a split of a given set of tests into buckets
that should be run on parallel runners, similarly to the built-in
capability in CCI.

**Note:** This action runs the committed bundle `dist/index.js`, which is not
auto-compiled from the ts source. If you change the source or the dependencies,
run `npm ci && npm run build` and commit the rebuilt bundle. The static checks
in CI run `scripts/check-split-tests-bundle.py`, which rebuilds the bundle and
fails if it differs from the committed one.
