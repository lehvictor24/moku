# moku — Bilingual Manga Reader (Android / Kotlin)

## Project overview
Android app for reading Japanese manga with optional English translation overlay.
Imports mokuro-processed volumes (`.mokuro` JSON + images), stores them in app-private
storage, and lets the user read JP/EN side-by-side with OCR word lookup.

## Key architectural decisions
- **MVVM** — `ViewModel` + `LiveData`, no Compose (XML ViewBinding throughout)
- **Navigation Component** — single `MainActivity`, three fragments:
  `LibraryFragment` → `ReaderFragment` → `SyncEditorFragment`
- **Room** — two tables: `Volume` (id, title, volume, pagesJson, isEnglish),
  `VolumeMeta` (id, lastPage, bookmarksJson, syncAnchorsJson, pairedEnId)
- **SAF** — all file access via `DocumentFile` / content URIs; no direct filesystem reads
- **No INTERNET permission** — removed after auto-translate was dropped; app is fully offline

## Critical files

### Data / persistence
| File | Purpose |
|------|---------|
| `data/AppDatabase.kt` | Room DB singleton |
| `data/Volume.kt` | Room entity |
| `data/VolumeMeta.kt` | Room entity — reading progress, bookmarks, sync anchors, EN pairing |
| `model/VolumeListItem.kt` | UI model (assembled from Volume + VolumeMeta) |
| `model/MangaPage.kt` | Page model: imgPath, imgFilePath, width, height, blocks |
| `model/TextBlock.kt` | OCR block: box, vertical, lines |
| `model/SyncAnchor.kt` | JP↔EN page sync anchor |
| `model/Bookmark.kt` | Bookmark with page + optional thumbnail path |

### Utilities
| File | Purpose |
|------|---------|
| `util/ImageStorage.kt` | Save/load/delete page images in `filesDir/images/<volumeId>/`; `saveImage(ctx, id, idx, uri)` and `saveImageBytes(ctx, id, idx, bytes)` both decode + scale to max 1440px JPEG 85% |
| `util/MokuroParser.kt` | Parses `.mokuro` / JSON → `ParsedVolume(title, volume, pages)` |
| `util/Dictionary.kt` | JMdict lookup; `@Volatile index`; `copyFromUri` streams to cache file; `loadFromFile` parses; `tokenize` does greedy longest-match |
| `util/BugLogger.kt` | Installs as uncaught-exception handler; appends to `filesDir/crash_log.txt`; rotates at 100 KB; `getShareUri` returns FileProvider content URI |
| `util/SyncResolver.kt` | Interpolates EN page from JP page using `List<SyncAnchor>` |

### UI
| File | Purpose |
|------|---------|
| `ui/library/LibraryFragment.kt` | Import UI; JP folder + JP ZIP/CBZ pickers; EN folder + EN ZIP/CBZ pickers; share-logs 🐛 button |
| `ui/library/LibraryViewModel.kt` | All import logic — see Import logic section below |
| `ui/library/VolumeAdapter.kt` | RecyclerView adapter; plain `TextView` used for Pair/Unpair buttons (not `MaterialButton`) to avoid theme-imposed 36dp min-height |
| `ui/reader/ReaderFragment.kt` | Page display, OCR overlay, JP↔EN switching, bookmarks |
| `ui/reader/ReaderViewModel.kt` | Reader state, page navigation, bookmark management |
| `ui/sync/SyncEditorFragment.kt` | Creates/edits sync anchors with image preview |
| `ui/overlay/OcrOverlayView.kt` | Custom view rendering OCR text blocks; tap → dictionary lookup |

### Manifest / config
| File | Note |
|------|------|
| `AndroidManifest.xml` | FileProvider declared (`com.mokuro.reader.fileprovider`); no INTERNET permission |
| `res/xml/file_paths.xml` | FileProvider paths config (`files-path name="logs"`) |
| `res/drawable/bg_compact_button.xml` | Ripple + stroke drawable used for compact TextView buttons |
| `MokuroApp.kt` | Installs `BugLogger`; starts background JMdict load; exposes `dictEntryCount: MutableLiveData<Int>` |

## Import logic (`LibraryViewModel.kt`)

### JP folder import — `importJpFolderSmart()`
Auto-detects the folder structure:
1. `.mokuro` at folder root + images alongside → **single volume**
2. `.mokuro` at folder root + imgPath has subdir prefix (e.g. `Vol1/001.jpg`) → images read from that subdir
3. Multiple `.mokuro` files at root level → **each becomes a separate volume**
4. Subdirectories each containing a `.mokuro` → **batch import** (one volume per subdir, sorted by name)
5. Mix of root-level + subdir-level `.mokuro` → imports all

### JP zip import — `importJpZipInternal()`
- Streams zip entries one at a time (no OOM)
- Finds `.mokuro` entry for metadata; saves images via `ImageStorage.saveImageBytes`
- Matches pages by filename, positional fallback

### EN import
- **`importEnParentFolder`** — subdirs + zip/cbz files within the folder are each one chapter; merged in alphabetical order into one EN volume
- **`importEnSingleZip`** — single zip/cbz as one EN chapter

### EN pairing
- `pairedEnId` column: `null` | bare ID (legacy) | JSON array `["id1","id2"]`
- `parsePairedEnIds()` handles all three forms
- EN pairing is only auto-applied when **exactly one** JP volume was just imported; batch imports skip auto-pairing

### `performImport()` flow
```
buildJp(ctx) → List<VolumeListItem>
  size == 1 && enSource != null → import EN, auto-pair, toast "Imported and paired"
  size > 1                      → toast "N volumes imported" (no auto-pair)
  size == 1 && enSource == null → toast "Volume added"
```

## Gotchas / lessons learned
- **`DocumentFile.listFiles()`** on a tree URI returns child `TreeDocumentFile` objects — do NOT try to re-create them with `fromTreeUri` (wrong URI type). Use the returned objects directly.
- **MaterialButton min-height** — Material theme enforces 36dp minimum regardless of XML `minHeight`. Pair/Unpair buttons use plain `TextView` + `bg_compact_button.xml` ripple drawable to avoid this.
- **`pairedEnId` legacy format** — old rows store a bare string ID; `parsePairedEnIds()` handles both the bare-string and JSON-array forms.
- **Dictionary OOM** — loading a 30-60 MB JMdict JSON into a string twice caused OOM. Fixed by `copyFromUri` (stream to disk first) + `loadFromFile` (read from disk). Status is communicated via `MokuroApp.dictEntryCount` LiveData observed by the fragment.
- **ZipInputStream** — call `entry = zis.nextEntry` to advance; `readBytes()` reads the current entry fully. Process each image immediately and discard bytes before moving to the next entry.

## Build
- AGP 8.4.2 · Kotlin 1.9.24 · KSP 1.9.24-1.0.20 · Gradle 8.7
- minSdk 26, targetSdk 34, compileSdk 34
- `android:largeHeap="true"` (needed for large volume imports)
- CI: `.github/workflows/build-apk.yml` — debug APK on every push, signed release APK on push to `main` (requires `KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` secrets)

## Development branch
Active: `claude/mokuro-android-kotlin-K7U3S` → merges to `main`
