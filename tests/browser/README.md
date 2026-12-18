# Browser tests

They load the page the APK bundles and stand in for the Android side with a
fake `ScribeNative`, so the screens can be checked without a phone.

```
node standalone/build.mjs
npm i playwright
node tests/browser/smoke-test.mjs      # loads as web page, old app shell, full app shell
node tests/browser/organise-test.mjs   # folders, naming, renumbering, subjects, renaming
node tests/browser/share-test.mjs      # multi-select by subject, combined file, Google Drive file
node tests/browser/queue-test.mjs      # queue list stays short and still, naming hand-over, folder check
node tests/browser/restore-test.mjs    # restoring an export (old and new layout); EXPORT_FILE=… to try a real one
node tests/browser/recordings-test.mjs # record → list → transcribed → opens; recovered notice; failed + Retry;
                                       # Export (all/session/range/selected/one, md/txt/docx); automatic export;
                                       # a lost list rebuilt from the app; rename and sessions; start-up survives a broken part
```

Set `CHROMIUM=/path/to/chrome` if Playwright's own browser is not installed.
