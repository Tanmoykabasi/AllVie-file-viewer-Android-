# AllVie 4.2

## Recents

- Successfully opened documents are recorded even when the viewer closes before the history save finishes.
- Pending opens are saved in submission order, and file identity checks run off the UI thread.
- Opening an existing document moves its entry to the top without restarting the app.
- Verified MediaStore IDs and accessible canonical paths identify equivalent references without merging unrelated files that merely share a name.
- Confirmed missing references are pruned; temporary provider or permission failures keep their entries available for a later retry.

## Original document references

- External documents open directly from their original URI instead of creating managed snapshots.
- Recents store the original reference and opening timestamp; document metadata is resolved from the source.
- Existing history is migrated to the reference-based schema while preserving opening timestamps.
- Deleted, moved, or inaccessible original documents show **Selected file not found.** when they cannot be opened.

## PDF reading position

- Saved PDF page and scroll offset are restored when reopening a document.
- Verified aliases share reading position so Files and external opening routes resume the same document.

## Release

- Version name: **4.2**; Android version code: **6**.
- Android 8.0 / API 26 and later.
- The APK retains the v4.1 signing identity so existing installations can update without clearing their data.
