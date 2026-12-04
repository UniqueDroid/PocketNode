# Vendored libraries

Third-party files of the web admin, copied unchanged from the npm packages below (`npm pack <package>@<version>`).
Each package's licence sits next to its files as `LICENSE`. `WebAssetsTest` checks that this table lists every file
in `vendor/` and that each sha256 matches. To update a library: fetch the new tarball, copy the same files, update
the rows and the pinned version in `WebAssetsTest`.

| Package | npm tarball integrity |
|---|---|
| marked@15.0.12 | sha512-8dD6FusOQSrpv9Z1rdNMdlSgQOIP880DHqnohobOmYLElGEqAL/JvxvuxZO16r4HtjTlfPRDC1hbvxC9dPN2nA== |
| dompurify@3.2.6 | sha512-/2GogDQlohXPZe6D6NOgQvXLPSYBqIWMnZ8zzOhn09REE4eyAzb+Hed3jhoM9OkuaJ8P6ZGTTVWQKAi8ieIzfQ== |
| pdfjs-dist@4.10.38 | sha512-/Y3fcFrXEAsMjJXeL9J8+ZG9U01LbuWaYypvDW2ycW1jL269L3js3DVBjDJ0Up9Np1uqDXsDrRihHANhZOlwdQ== |

| File | Package | File in the package | sha256 |
|---|---|---|---|
| `marked/marked.esm.js` | `marked@15.0.12` | `package/lib/marked.esm.js` | `29e25cdf1a06075c90e9885af06ddd23fb22a5424ed23a61dda986c73a8af641` |
| `marked/LICENSE` | `marked@15.0.12` | `package/LICENSE.md` | `8e3a3f82f59a60958f56ca08f445647c32a4733dc7ca6c2c46f6eb898471ab9c` |
| `dompurify/purify.es.mjs` | `dompurify@3.2.6` | `package/dist/purify.es.mjs` | `4b95c409255f7253ea09bc348e2467702224594adf021ba013295d829c1bd30f` |
| `dompurify/LICENSE` | `dompurify@3.2.6` | `package/LICENSE` | `1b02e03c3fb4f87d476c128f0eb9def1f5a1709d28b180465228bd41574623b7` |
| `pdfjs/pdf.min.mjs` | `pdfjs-dist@4.10.38` | `package/build/pdf.min.mjs` | `27fc2a057a00f92a4334ad06e17dbd7259912954e9fb7f76400bcca5fd190a9c` |
| `pdfjs/pdf.worker.min.mjs` | `pdfjs-dist@4.10.38` | `package/build/pdf.worker.min.mjs` | `1baa1844c89c80a5b2797c916e75ab29254be46d8e9cb53cb6364d7aad84be36` |
| `pdfjs/LICENSE` | `pdfjs-dist@4.10.38` | `package/LICENSE` | `0d542e0c8804e39aa7f37eb00da5a762149dc682d7829451287e11b938e94594` |

The files end with a `sourceMappingURL` comment; the maps are not shipped (a browser asks for them only with its
developer tools open).
