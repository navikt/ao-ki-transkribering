# Tiptap referat-editor

`referat-editor.js` is a prebuilt, minified bundle of Tiptap 3 (`@tiptap/core`,
`@tiptap/pm`, `@tiptap/starter-kit`) that exposes `window.ReferatEditor.create`.
It is built from `tools/referat-editor/` (MIT-licensed dependencies) and served
locally; there is no CDN request and no build step at deploy time.

Rebuild after changing `tools/referat-editor/src/editor.js` or bumping versions:

```bash
cd tools/referat-editor && npm ci && npm run build
```

Commit the rebuilt bundle together with the source.
