# Samsung Notes import for xnotes: plan

Status: draft, 2026-12-06. Branch/worktree: `samsung-convert`.

## Goal

Import Samsung Notes exports (`.sdocx`) into xnotes as editable `.xnote` files: handwriting comes
over as real strokes with pressure, and annotated PDFs come over as the original PDF with the ink on
top, not as images.

## What we know about the format

The `.sdocx` format has been reverse engineered in 2026. The most complete source is
[twangodev/sdocx](https://github.com/twangodev/sdocx) (Rust, GPL-3.0), with a byte-level spec in
`docs/file-format.md`, derived from Samsung Notes 4.4.45. Independent decoders that agree with it:
[squ1dd13/sdocx2pdf](https://github.com/squ1dd13/sdocx2pdf) (Rust, MIT),
[bxff/samsung-notes-format](https://github.com/bxff/samsung-notes-format) (Python, MIT) and the
[musaab.io write-up](https://musaab.io/posts/2026/reverse-engineering-samsung-notes/).

The file is a ZIP:

- `note.note`: note metadata and the flowing typed text.
- `pageIdInfo.dat`: page order.
- `<UUID>.page`: one per page. Header (size, background, PDF background records), then layers of
  objects (strokes, text boxes, images, shapes...), then a trailer "Page for SAMSUNG S-Pen SDK".
- `media/mediaInfo.dat` and `media/*`: embedded files, named `<media_id>@<name>`, including the
  background PDFs and `.spi` files (Samsung's own image format, only partly decoded).
- `end_tag.bin`, plus a copy appended after the ZIP's end, which normal ZIP readers ignore.

Strokes store per point: x/y (delta coded, Q10.5 fixed point), pressure, tilt and orientation
(Q3.12), and a timestamp; per stroke: colour, width and a pen name such as
`com.samsung.android.sdk.pen.pen.preload.FountainPen`.

A PDF background is stored per page as `(media_id, page_index, rectangle)`, so one note can draw
on pages of several PDFs, in any order, and reuse a page.

Not solved upstream: locked (encrypted) notes, the `.spi` format, alpha in stroke colours, and the
full layout of the rarer object types.

## What we tested

Three of Filip's notes, run through twangodev's CLI (v1.2.0):

| Note | Pages | Strokes | Pens | Background |
|---|---|---|---|---|
| Ex 8 | 3 | 1,934 | FountainPen | one-page grid PDF, used on every page |
| Project | 1 | 475 | FountainPen | grid PDF, plus a typed title |
| lecturenotes-margins | 69 | 6,553 | FountainPen, Marker4 (19) | 10 lecture PDFs |

All three parsed with every stored hash matching. The ink rendered correctly and lined up exactly
when laid over the background PDF page that the page's record names. Every point had pressure. The
CLI's own PDF export refused all three (it does not support PDF backgrounds yet), so we rendered the
PDF pages ourselves for the check. No images, shapes or other objects were in any of them.

## How xnotes stores the same things

- A `.xnote` is a ZIP with `manifest.json` and assets (`format/DocumentCodec.kt`).
- A note has at most one background PDF (`Document.pdfFile`); each page points into it with
  `Page.pdfPage`. Inserting another PDF appends it to that one (`platform/PdfJoin.kt`,
  `Editor.insertPdfAfter`).
- A stroke has a `Tool`, a `ToolConfig` style and samples `Sample(x, y, pressure, t)`. No tilt.
- Pages are measured in document pixels at 150 DPI. Samsung pages are 1,752 units wide.

## Licence

xnotes is MIT and contributions are licensed MIT (CONTRIBUTING.md). twangodev's code is GPL, so we
must not copy or translate it. We write our own reader from the spec document, and use the MIT
projects as reference code. twangodev's CLI can still be run outside the repo to check our output.

## Plan

### 1. A `.sdocx` reader in Kotlin

New `format/SamsungNotes.kt` next to `DocumentCodec.kt`, using `java.util.zip`. It reads only what
the import needs:

- page order from `pageIdInfo.dat`;
- per page: size, background colour, PDF background records;
- layers, and in them stroke objects: points, pressure, timestamps, colour, width, pen name;
- the media table, to find each `media_id`'s file.

Other object types are counted and skipped, not decoded. A locked note is detected and reported.

### 2. Conversion into an xnotes document

- **Pages**: one xnotes page per Samsung page, in `pageIdInfo.dat` order, with coordinates scaled
  from 1,752 units to the xnotes page width.
- **PDF backgrounds**: join all PDFs the note uses into one with `PdfJoin`, in order of first use,
  and map each page's `(media_id, page_index)` to its index in the joined file. Repeated and
  reordered pages are just repeated indices. The grid paper is a PDF too, so it comes over the same
  way and looks identical.
- **Pages without a PDF**: plain pages with Samsung's background colour.
- **Layers**: all layers merged into the page, in stored order.
- **Strokes**: mapped by pen family (below). Pressure and timestamps carry over; tilt and
  orientation are dropped.
- **Width**: xnotes reshapes pressure with its own curve, so the width scale per pen family is
  tuned by eye against Samsung Notes on the tablet.
- **Typed text** (for example the "Project" title): not in v1. Could become a `TextItem` later.

### 3. Pen mapping

Mapped by the root of the pen name rather than exact names, so new numbered variants (`Marker5`)
land in the right family. Unknown names fall back to `PEN` with their colour and width, and are
named in the import summary.

| Samsung pens | xnotes tool |
|---|---|
| FountainPen, MontblancFountainPen, InkPen, InkPen2, DefaultPen, StraightInkPen2 | `PEN` |
| Marker, Marker2/3/4, StraightMarker, StraightHighlighter, UnknownMarker | `HIGHLIGHTER` |
| MontblancCalligraphyPen, ObliquePen, ChineseBrush, Brush, BrushPen | `CALLIGRAPHY` (or `TAPER`) |
| Pencil, Pencil2/3, ColoredPencil, Crayon2 | `PEN`, slightly see-through |
| WaterColorBrush, OilBrush3, AirBrushPen, MagicPen | `PEN`, keeping colour and transparency |

The highlighter is the one that must be right: it has to stay translucent and sit under the ink.

The pen sampler (2026-12-06) confirmed the six pens in the current Samsung Notes menu: Default pen
is `FountainPen`, Calligraphy `ObliquePen`, Ballpoint `InkPen2`, Pencil `Pencil2`, Brush
`BrushPen`, Highlighter `Marker4`. Also learned from it:

- A pen with its taper turned off sets property bit 4, "fixed width" (the ballpoint), or bit 11,
  "fixed opacity" (the pencil). Either one imports with pressure off.
- The ballpoint's dashed and dotted lines are style field 14, the line type: 1 dashed, 2 dotted.
  Both import as xnotes' dashed pen: dash 3 widths and gap 3 widths for dashed, a dot and gap of
  2 widths for dotted, measured from Samsung's rendering.
- Auto-shapes (square, circle) and resized strokes are stored as ordinary strokes with their final
  points. A highlighter bar drawn straight is an ordinary stroke too, not a two-point one.
- Still untested: colours other than black, the opacity slider, and an eraser splitting a stroke.

### 4. In the app

- The explorer's import (`requestImport` / `commitImport`) also accepts `.sdocx`, several at once,
  and writes a new `.xnote` beside the others.
- It runs in the background like a PDF import and can be cancelled.
- If anything was skipped (images, shapes, voice, typed text, unknown pens, a locked note), one line
  after the import says what.

### 5. Testing

- Unit tests on the JVM against small committed `.sdocx` fixtures: page count, PDF mapping, point
  counts, stroke bounds.
- A script outside the repo that runs twangodev's CLI on the same files and compares the numbers.
- Filip's own notes stay out of the repo. Committed fixtures come from throwaway notes made on the
  tablet, in particular one **pen sampler** note with a labelled scribble from every Samsung pen. It
  confirms the pen table, gives samples for width tuning, and is safe to commit.
- Final check: import all three real notes on the tablet (Galaxy Tab S8+, S Pen) and compare them
  side by side with Samsung Notes.

## Order of work

1. Reader and conversion (steps 1 and 2), with a JVM test that imports the three real notes
   locally.
2. Pen sampler note on the tablet; fill in and tune the pen table.
3. Import entry point in the explorer and the skipped-content summary.
4. Committed fixtures and tests; tablet check.

## Open questions

1. **Upstream or fork only?** This is a large new feature and the maintainer may not want it.
   Recommendation: open an issue on `shardulvs/xnotes-android` asking before polishing it into a PR.
2. **Grid paper: keep the PDF or convert to xnotes' grid template?** Recommendation: keep the PDF
   in v1. It is exact and needs no template recognition.
3. **Locked notes** cannot be read. Recommendation: detect them and tell the user to unlock the
   note in Samsung Notes and export again.
