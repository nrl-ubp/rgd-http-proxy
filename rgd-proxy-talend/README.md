# Talend IMP Transformation

`rgd-proxy-talend` provides the `TALEND_IMP` file format handler. It is loaded by the hub alongside the generic JSON file transformer.

Keep the JSON file jobs in `proxy.file-transform.config-file` and Talend jobs in the separate file selected by `proxy.file-transform.talend-config-file`. Each file contains a JSON array of job configurations. Talend jobs require `format: "TALEND_IMP"`, a `talend-map-file`, and `processing-context.Action` set to `Protect` or `Unprotect`.

The Talend handler preserves the BOM and line endings, transforms configured `table|column` values through RPS in batches, and rejects malformed mapped CSV records rather than publishing a partial result.