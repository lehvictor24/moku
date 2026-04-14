# moku

A bilingual manga reader for Android. Read Japanese manga with an optional English translation overlay, side-by-side on the same device.

moku imports volumes processed by [mokuro](https://github.com/kha-white/mokuro), which adds OCR text blocks to each page. Tap any Japanese word to look it up in the built-in dictionary.

---

## Features

- **Bilingual reading** — flip between the JP scan and the EN translation on the same page
- **OCR word lookup** — tap a word in the Japanese text overlay to see its reading and English meanings
- **Side drawer import** — import JP volumes from folders, ZIP/CBZ archives, or standalone `.mokuro` files
- **EN-only import** — add English translations without needing a JP source at the same time
- **Smart name parsing** — strips quality tags, scanlator brackets, and noise from folder names; extracts volume/chapter numbers and produces clean display titles
- **Multi-select import** — when a folder contains several volumes, choose which ones to import from a checklist
- **Watch folder** — designate a folder that is scanned for new content every time the app launches
- **JP↔EN sync** — set page-level anchors so the EN overlay always tracks the correct page, even when page counts differ
- **Bookmarks** — save and jump to pages with thumbnail previews
- **JMdict dictionary** — load the full JMdict JSON for complete Japanese word coverage
- **Anki export** — tap words while reading to add flashcards; export a TSV deck importable into Anki/AnkiDroid
- **Backup & Restore** — export the entire library index (no images) as JSON; restore on a new device and re-import images

---

## Requirements

- Android 8.0 (API 26) or later
- Manga volumes pre-processed by [mokuro](https://github.com/kha-white/mokuro), which generates a `.mokuro` JSON file alongside each volume's page images

mokuro processes a folder of manga scans and produces one `.mokuro` file per volume containing OCR text, bounding boxes, and image metadata. moku reads these files during import.

---

## Building

```bash
./gradlew assembleDebug
```

A signed release APK is also built automatically by the GitHub Actions workflow (`.github/workflows/build-apk.yml`) on every push to `main`, provided the following repository secrets are set:

| Secret | Purpose |
|--------|---------|
| `KEYSTORE_BASE64` | Base64-encoded keystore file |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Key alias inside the keystore |
| `KEY_PASSWORD` | Key password |

**Build environment:** AGP 8.4.2 · Kotlin 1.9.24 · KSP 1.9.24-1.0.20 · Gradle 8.7 · minSdk 26 · targetSdk 34

---

## Getting started

### 1. Prepare your manga

Run mokuro on a folder of manga scans:

```bash
mokuro /path/to/My_Manga_Vol1/
```

This produces `My_Manga_Vol1.mokuro` alongside the page images. The app supports volumes where:
- The `.mokuro` file and images are in the **same folder**
- The `.mokuro` file is in a **parent folder** and images are in a named subfolder
- The `.mokuro` file and images are in a **ZIP or CBZ** archive

### 2. Import a JP volume

Open the side drawer (tap **☰** in the top bar) and choose one of:

| Button | What it does |
|--------|-------------|
| **JP folder** | Pick a folder — auto-detects `.mokuro` files at the root or in subfolders. Single volumes import directly; multiple volumes show a checklist. |
| **JP ZIP** | Pick one or more ZIP/CBZ archives that each contain a `.mokuro` file and images. |
| **.mokuro** | Pick a standalone `.mokuro` file, then optionally pick an **Images folder** separately (for cases where the metadata and images are in different locations). |

Tap **Import** to confirm. The volume appears in the library immediately.

### 3. Import an EN translation (optional)

In the same drawer session, also pick an EN source before tapping Import:

| Button | What it does |
|--------|-------------|
| **EN folder** | Pick a parent folder — each direct subfolder and ZIP/CBZ inside it is treated as one chapter; all chapters are merged in alphabetical order into a single EN volume. |
| **EN ZIP** | Pick a single ZIP/CBZ as a one-chapter EN volume. |

EN volumes can also be imported on their own (without any JP source) — just pick an EN source and tap Import with no JP source selected.

When exactly one JP volume is imported in the same action as one EN source, they are automatically paired. For batch imports, pair manually using the **Pair** button on the volume card.

---

## How it works

### Architecture

moku uses **MVVM** with Android ViewBinding throughout. There is no Jetpack Compose. All file access goes through the Storage Access Framework (SAF) using `DocumentFile` and content URIs — no direct filesystem reads, so no storage permissions are needed. The app has no internet permission and works fully offline.

```
MainActivity (single activity)
  └── Navigation Component
        ├── LibraryFragment   ← library list + side drawer (import, utilities)
        ├── ReaderFragment    ← page display, OCR overlay, JP↔EN switching
        └── SyncEditorFragment ← create / edit JP↔EN sync anchors
```

### Data layer (Room)

Two database tables:

| Table | Columns |
|-------|---------|
| `Volume` | `id`, `title`, `volume`, `pagesJson` (serialised page list), `isEnglish` |
| `VolumeMeta` | `id`, `lastPage`, `bookmarksJson`, `syncAnchorsJson`, `pairedEnId` |

Page images are copied from their source URIs into `filesDir/images/<volumeId>/` as scaled JPEG files (max 1440px on the long edge, 85% quality) using `ImageStorage`. The database only stores the internal paths — images can be re-imported independently of the library index.

### Import pipeline

**JP folder import (`importJpFolderSmart`)**

1. `detectJpSources()` scans the chosen tree without importing anything. It looks for:
   - `.mokuro` files at the folder root (images are siblings or in a named subfolder)
   - Subdirectories that each contain a `.mokuro` file
   - ZIP/CBZ files that contain a `.mokuro` entry
2. If one source is found, it imports directly.
3. If multiple sources are found, `multiSelectPrompt` LiveData fires, the fragment shows a checklist dialog (all items pre-ticked), and the user chooses which to import.

**JP ZIP import (`importJpZipInternal`)**

Streams the ZIP one entry at a time to avoid OOM. The `.mokuro` entry is parsed for metadata; image entries are scaled and saved as they are encountered. Pages are matched to the `.mokuro` manifest by filename, with a positional fallback.

**EN folder import (`importEnParentFolder`)**

All direct subdirectories and ZIP/CBZ files inside the chosen folder are sorted alphabetically and treated as chapters. Each chapter's images are merged in order into a single EN volume stored under one `Volume` row with `isEnglish = true`.

**Standalone `.mokuro` import (`importJpMokuroInternal`)**

Reads the `.mokuro` file from wherever it lives, then reads images from a separately chosen images folder (or an empty list if none is provided). Delegates to the same `importSingleJpVolume` path used by all other JP imports.

**Name parsing (`NameParser`)**

Folder and file names are cleaned using regex patterns before being used as display titles:
- Bracketed tokens `[Scanlator]`, `(Digital)`, `{HQ}` are stripped
- Volume markers (`v01`, `Vol.2`, `Volume 03`, `tome 1`) and chapter markers (`ch001`, `Chapter 5`) are extracted
- Noise words (`digital`, `hq`, `web`, `scan`, `raw`) are removed
- Titles that are all-uppercase or all-lowercase are converted to Title Case
- `sortKey()` produces `"lowercase title|zero-padded-number"` so same-series volumes sort and group together

### Reader

`ReaderFragment` loads the page list from Room and renders pages using `ImageView`. On each page, `OcrOverlayView` draws the OCR text blocks from the `.mokuro` data as invisible tap targets scaled to match the displayed image size.

Tapping a block tokenises the text using `Dictionary.tokenize()` (greedy longest-match against the JMdict index) and opens `DictSheet` with readings and meanings for the tapped word.

### JP↔EN sync

When a JP volume has a paired EN volume, the reader shows both side-by-side (or toggleable). `SyncResolver` maps a JP page index to the corresponding EN page:

1. If there is an exact anchor for the JP page, use it directly.
2. If the JP page falls between two anchors, linearly interpolate the EN page.
3. If the JP page is beyond all anchors, extrapolate using the nearest anchor's offset.

Anchors are created in `SyncEditorFragment`: the user sets anchor pairs by scrubbing through both volumes simultaneously and tapping **Set anchor here**.

### Watch folder

`setWatchDirectory()` persists the chosen tree URI in SharedPreferences. On every `LibraryViewModel.init`, `checkWatchDirectory(showProgress = false)` runs silently:
- Lists children of the watch folder
- Compares against a `watch_dir_seen` set (child names stored as JSON in SharedPreferences)
- Imports any new JP volumes (folders with `.mokuro`, ZIP files classified as JP)
- Updates the seen set so the same content is never imported twice

### JMdict

The full JMdict JSON (~50 MB) is an optional load. `Dictionary.copyFromUri()` streams the user-chosen file to disk first to avoid OOM from double-buffering, then `loadFromFile()` parses it into an in-memory index keyed by all surface forms and readings. Lookup is greedy longest-match: starting at each character of the tapped block's text, the longest matching dictionary entry wins.

A built-in mini-dictionary of ~20 common words is always available as a fallback.

### Anki export

Tapping a word in `DictSheet` adds it to `AnkiManager`'s card store (`anki_cards.json` in `filesDir`). `exportTsv()` writes a 3-column tab-separated file with Anki header comments (`#separator:Tab`, `#html:true`) that can be imported directly into Anki desktop or AnkiDroid.

---

## File layout

```
app/src/main/java/com/mokuro/reader/
  data/
    AppDatabase.kt          Room DB singleton
    Volume.kt               Volume entity
    VolumeMeta.kt           Progress, bookmarks, sync anchors, EN pairing
  model/
    Models.kt               TextBlock, MangaPage, SyncAnchor, Bookmark, DictEntry, VolumeListItem
  ui/
    library/
      LibraryFragment.kt    Side drawer, pickers, import flow
      LibraryViewModel.kt   All import logic, watch folder, backup/restore
      VolumeAdapter.kt      RecyclerView adapter for the library list
    reader/
      ReaderFragment.kt     Page display, OCR overlay, bookmarks
      ReaderViewModel.kt    Page navigation, bookmark management
      OcrOverlayView.kt     Custom view: tap-to-lookup text block rendering
    sync/
      SyncEditorFragment.kt Create/edit JP↔EN sync anchors
      SyncEditorViewModel.kt
      AnchorAdapter.kt
    BookmarksSheet.kt       Bottom sheet for bookmark list
    DictSheet.kt            Bottom sheet for dictionary lookup result
  util/
    AnkiManager.kt          Flashcard store and TSV export
    BackupManager.kt        JSON backup and restore
    BugLogger.kt            Uncaught-exception crash log with share intent
    Dictionary.kt           JMdict load, index, and tokenise
    ImageStorage.kt         Save/load/delete page images in app-private storage
    MokuroParser.kt         Parse .mokuro JSON → ParsedVolume
    NameParser.kt           Smart title/volume/chapter extraction from filenames
    SyncResolver.kt         Interpolate EN page from JP page + anchor list
  MainActivity.kt
  MokuroApp.kt              Application class; installs BugLogger, starts JMdict load
```
