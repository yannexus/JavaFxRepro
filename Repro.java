import javafx.application.Application;

/**
 * Standalone GUI reproducer for the JavaFX/Windows DirectWrite crash in
 * {@code JFXTextRendererGetGlyphOffsets} (javafx_font.dll, RVA 0x7518).
 *
 * <p>This is a real JavaFX application, not a harness that calls {@code prefHeight}
 * in a loop. The window shows a conversation column with a collapsed
 * "agent activity" summary row — the same shape as {@code ToolGroupView}. Expanding
 * that row builds one tool row and puts a multi-line detail Label on screen for the
 * first time, which is exactly what the application was doing when it crashed:</p>
 *
 * <pre>
 *   Scene.doLayoutPass
 *     -&gt; Parent.layout (nested rows)
 *       -&gt; VBox.getAreaHeights
 *         -&gt; ScrollPaneSkin.computePrefHeight
 *           -&gt; StackPane
 *             -&gt; LabeledSkinBase.computePrefHeight
 *               -&gt; PrismTextLayout.shape / layout
 *                 -&gt; DWGlyphLayout.renderShape
 *                   -&gt; JFXTextRenderer.GetGlyphOffsets   &lt;- fault
 * </pre>
 *
 * <p>The detail node chain, the CSS (mono family list, 14px, padding 8/10, max height
 * 140) and the {@code wrapText=false} / {@code maxWidth=USE_PREF_SIZE} settings are
 * copied from {@code FStatusRow.detail(String)}. The bundled JetBrains Mono TTF can
 * be loaded with {@code --fontfile} so the font resource matches the application's
 * (a font installed system-wide would be a different resource).</p>
 *
 * <p>Two logs make a hard crash diagnosable: before every expansion the case text is
 * written to {@code current-case.txt}, and progress goes to {@code repro.log}. A JVM
 * that dies mid-layout therefore leaves the offending text on disk.</p>
 *
 * <p>Usage:</p>
 * <pre>
 *   java -cp "&lt;classes&gt;;&lt;javafx jars&gt;" Repro --matrix --out out
 *   java -cp ... Repro --session &lt;session.json&gt; --fontfile &lt;JetBrainsMono-Regular.ttf&gt;
 *   java -cp ... Repro --file cases.txt --start 120 --count 1
 *   java -cp ... Repro --manual            # expand the row yourself, one case per expansion
 * </pre>
 *
 * <p>Options: {@code --matrix}, {@code --file}, {@code --session},
 * {@code --session-detail}, {@code --out}, {@code --start}, {@code --count},
 * {@code --burst}, {@code --dwell}, {@code --width}, {@code --size}, {@code --font},
 * {@code --fontfile}, {@code --smoothing}, {@code --gc}, {@code --cold-font},
 * {@code --probe}, {@code --manual}, {@code --raw-preview}, {@code --list}.</p>
 */
public final class Repro {

  /** Launch class on purpose: JavaFX on the class path rejects an Application subclass as main. */
  public static void main(String[] args) {
    Application.launch(ReproApp.class, args);
  }

  private Repro() {
  }
}
