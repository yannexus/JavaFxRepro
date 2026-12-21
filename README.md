# Reproducer: JVM dies in `JFXTextRendererGetGlyphOffsets` (Windows, DirectWrite)

A small standalone JavaFX application that reproduces a native crash inside
`javafx_font.dll`:

```
EXCEPTION_ACCESS_VIOLATION (0xc0000005), reading address 0x0
javafx_font.dll + 0x7518          ; movss xmm0,[rdx+rax*8]  with RDX=RAX=0, RSI=2
OS.JFXTextRendererGetGlyphOffsets
  <- JFXTextRenderer.GetGlyphOffsets
  <- DWGlyphLayout.renderShape(+301)
  <- DWGlyphLayout.layout(+429)
  <- PrismTextLayout.shape / layout
  <- LabeledSkinBase.computePrefHeight
  <- ... ScrollPaneSkin.computePrefHeight <- VBox.getAreaHeights
  <- Parent.layout <- Scene.doLayoutPass (pulse)
```

No application code is involved: the whole program is the two `.java` files in this
folder (~260 lines), JavaFX only.

## The trigger

Two characters:

```
\u03AA\u1C7B
```

GREEK CAPITAL LETTER IOTA WITH DIALYTIKA, then OL CHIKI LETTER LA.
`cases/minimal-03AA-1C7B.txt` holds them as escapes; order does not matter.

The label is `wrapText=false` with `maxWidth = Region.USE_PREF_SIZE`, inside
`Label -> StackPane -> ScrollPane (fitToWidth=false, maxHeight=140) -> VBox -> VBox -> ScrollPane`,
on **JetBrains Mono Regular 14 px** loaded through `Font.loadFont(stream, 12)`
(an in-memory face, not an installed font) with `-fx-font-smoothing-type: lcd`.
The label is created while its ancestors are unmanaged; the script then expands the
group, so the label's first layout happens inside a normal pulse — that is the
`computePrefHeight` path from the report.

## Requirements

- Windows x64 (the fault is in DirectWrite).
- A full JDK, 24 or newer. Tested with 25.0.2+10.
- PowerShell 5.1 (built in) or PowerShell 7.
- `lib/` already contains the three OpenJFX 27.0.1 Windows jars (unmodified
  upstream artifacts, GPLv2+CE), so nothing needs to be downloaded.

## Run

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File run-repro.ps1
```

If `java` is not on `PATH`:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File run-repro.ps1 -Jdk "C:\Program Files\Java\jdk-25"
```

Expected on the affected machine: the window opens for about a second, then the JVM
dies and the console prints

```
CRASH CONFIRMED (native fault, JVM died).
  #  EXCEPTION_ACCESS_VIOLATION (0xc0000005) at pc=0x...7518
  j  ...OS.JFXTextRendererGetGlyphOffsets(J[FI)I+0
  j  ...DWGlyphLayout.renderShape(...)V+301
```

with `out\hs_err_<pid>.log`. On machines that do not fault it prints
`No crash in this run.`

Useful switches:

| switch | meaning |
| --- | --- |
| `-Count 3` | three runs, one JVM each, to show it is deterministic |
| `-List` | print every case index, length and escaped preview, then exit |
| `-ColdFont` | clear the font factory cache before each case |
| `-RawPreview` | log case text verbatim instead of `\uXXXX` escapes |
| `-CoreDump` | add `-XX:+CreateCoredumpOnCrash` (writes a large `.mdmp`) |
| `-Mode matrix` | run the 113-case synthetic matrix (CJK, emoji, ZWJ, RTL, long lines) |
| `-Mode session` | replay a recorded session snapshot instead |
| `-Start N` / `-Count N` | bisect, or run one case per JVM |
| `-Jdk`, `-FxDir`, `-FontFile`, `-Out` | override paths |

## Files

| File | Role |
| --- | --- |
| `Repro.java` | launcher (`Application.launch`); JavaFX on the class path requires it |
| `ReproApp.java` | the GUI, the four-step gesture per case, logging |
| `run-repro.ps1` | compiles both, resolves JDK/JavaFX/font, runs, reports the crash |
| `cases/minimal-03AA-1C7B.txt` | the two-character trigger |
| `fonts/JetBrainsMono-Regular.ttf` | the face the application shapes with |
| `lib/javafx-*-win.jar` | OpenJFX 27.0.1 |

Per case the app does: `PREPARE` (new text, group collapsed) → `EXPAND-GROUP`
(`frame=2`) → `EXPAND-DETAIL` (`frame=4`) → `COLLAPSE`. Before every expansion the
case text is written to `out\current-case.txt` and the step to `out\repro.log`, so a
hard crash always leaves the offending text on disk.

## What we know about the trigger

| text in the label | crash |
| --- | --- |
| `U+03AA U+1C7B` | 5 / 5 |
| `U+1C7B U+03AA` | 2 / 2 |
| `U+1C7B U+02B6 U+03AA` | 3 / 3 |
| 303-char / 6-line PowerShell error block (the original product trigger) | 2 / 2 |
| that block with every U+FFFD replaced by `?` | 2 / 2 |
| `U+03AA` alone, `U+1C7B` alone | never |
| `U+03AA` + U+02B6, `U+1C7B` + U+02B6 | never |
| `U+03AA` ×3, `U+1C7B` ×9, three Ol Chiki letters, three emoji | never |
| 68 × U+FFFD, 303 × `a` | never |
| 113-case synthetic matrix, 2776 harvested session strings | never |

So length, line count, wrapping and the replacement characters are irrelevant. What
matters is a pair of codepoints the primary family lacks and that DirectWrite
resolves through *different fallback faces* — consistent with the hypothesis that a
run comes back with `glyphCount > 0` and `glyphOffsets == NULL` (legal when all
offsets are zero) and the native copy loop dereferences it without a check.

The same binary does not fault on our other machines, so the fault also depends on
the machine's font/fallback state; if it does not crash here, `-Count 3 -ColdFont`
is worth one try, and please report the JDK/OS/font inventory.

## Send back

- `out\hs_err_<pid>.log`
- `out\repro.log`
- `out\current-case.txt` (the exact label text; it is UTF-8 and contains the two
  codepoints above)
