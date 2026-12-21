import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import javafx.animation.AnimationTimer;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.stage.Stage;

/**
 * The actual GUI: one conversation column, one collapsed activity group, and a
 * pulse-driven expand / collapse sequence that walks the case list.
 */
public final class ReproApp extends Application {

  /** JavaFX instantiates the class reflectively; the constructor must be public. */
  public ReproApp() {
  }

  // ------------------------------------------------------------------
  // Configuration
  // ------------------------------------------------------------------

  private final List<String> cases = new ArrayList<>();
  private Path outDir = Path.of(".");
  private Path logFile;
  private int startIndex;
  private int count = Integer.MAX_VALUE;
  private int burst = 1;
  private int dwellFrames = 4;
  private double sceneWidth = 760;
  private double fontSize = 14;
  private String fontFamilies =
      "\"JetBrains Mono\", \"Consolas\", \"Courier New\", monospace";
  private String fontFile = "";
  private String smoothing = "lcd";
  private int gcKilobytes;
  private boolean coldFont;
  private boolean probe;
  private boolean manual;
  private boolean listOnly;
  private boolean parsed;
  /** Session strings shorter than this are noise: no glyph run, no layout work.
   */
  private static final int MIN_SESSION_STRING = 8;

  /** Escape non-ASCII in every log line; the case file itself keeps the raw text. */
  private boolean rawPreview;

  // ------------------------------------------------------------------
  // UI
  // ------------------------------------------------------------------

  private Stage stage;
  private VBox rowsBox;
  private Button summaryButton;
  private Label bodyLabel;
  private Label detailLabel;
  private StackPane detailHost;
  private ScrollPane detailScroll;
  private VBox detailBox;
  private VBox rowBox;

  // ------------------------------------------------------------------
  // State machine
  // ------------------------------------------------------------------

  /** 0 = prepare case, 1 = expand, 2 = dwell, 3 = collapse, 4 = advance. */
  private int phase;

  /** Index of the case currently being prepared / shown. */
  private int cursor;

  /** Frames left in the dwell phase. */
  private int dwellLeft;

  /** Expansions left for the current case (--burst). */
  private int burstLeft;

  /** Last case index (exclusive). */
  private int limit;

  private AnimationTimer timer;
  private long frame;
  private boolean prepared;

  /** Whether the sub-row detail block is currently expanded. */
  private boolean detailExpanded;

  /** Keeps GC pressure reachable. */
  private long junkSink;

  @Override
  public void init() {
    parsed = parse(getParameters().getRaw());
  }

  @Override
  public void start(Stage primaryStage) {
    if (!parsed) {
      Platform.exit();
      return;
    }
    if (listOnly) {
      for (int i = 0; i < cases.size(); i++) {
        String text = cases.get(i);
        System.out.println("CASE " + i + " len=" + text.length()
            + " lines=" + text.split("\n", -1).length + " preview=" + preview(text));
      }
      System.out.println("cases=" + cases.size());
      Platform.exit();
      return;
    }
    if (cases.isEmpty()) {
      System.out.println("no cases; pass --matrix, --file <path> or --session <path>");
      Platform.exit();
      return;
    }
    try {
      initOutput();
      stage = primaryStage;
      buildUi();
    } catch (Exception error) {
      error.printStackTrace();
      Platform.exit();
      return;
    }
    limit = Math.min(cases.size(), startIndex + count);
    cursor = startIndex;
    log("java.version=" + System.getProperty("java.version")
        + " javafx.version=" + System.getProperty("javafx.version", "unknown")
        + " os=" + System.getProperty("os.name") + " " + System.getProperty("os.version"));
    log("font-families=" + fontFamilies + " size=" + fontSize + " width=" + sceneWidth
        + " fontfile=" + (fontFile.isBlank() ? "-" : fontFile));
    log("gc-pressure-kb=" + gcKilobytes + " max-mb=" + (Runtime.getRuntime().maxMemory() >> 20)
        + " burst=" + burst + " dwell=" + dwellFrames + " probe=" + probe
        + " manual=" + manual + " cold-font=" + coldFont);
    log("cases=" + cases.size() + " start=" + startIndex + " limit=" + limit);

    stage.show();
    // CSS is applied lazily to the placeholder label; the real font is reported per
    // expansion (see expandDetail), after the case label has been styled.
    if (manual) {
      try {
        prepare(cursor);
      } catch (IOException error) {
        log("HARNESS-ERROR " + error);
        error.printStackTrace();
        Platform.exit();
        return;
      }
      log("MANUAL: click the summary row to expand case " + cursor);
      return;
    }
    timer = new AnimationTimer() {
      @Override
      public void handle(long now) {
        frame++;
        if (gcKilobytes > 0) {
          pressure();
        }
        tick();
      }
    };
    timer.start();
  }

  @Override
  public void stop() {
    if (timer != null) {
      timer.stop();
    }
  }

  // ------------------------------------------------------------------
  // UI construction
  // ------------------------------------------------------------------

  /** Builds the conversation column with one collapsed activity group. */
  private void buildUi() throws IOException {
    Path css = outDir.resolve("repro.css");
    String smoothingRule = smoothing.isEmpty() ? "" : """
        * { -fx-font-smoothing-type: %s; }
        """.formatted(smoothing);
    Files.writeString(css, (smoothingRule + """
        .f-status-row-name { -fx-font-size: 13px; -fx-font-weight: 500; }
        .f-status-row-argument { -fx-font-size: 12px; }
        .f-status-detail { -fx-padding: 0 12 10 40; }
        .f-status-detail-content { }
        .f-status-detail-text {
            -fx-font-family: %s;
            -fx-font-size: %.2fpx;
            -fx-padding: 8 10 8 10;
        }
        .repro-summary {
            -fx-background-color: transparent;
            -fx-padding: 2 6 2 6;
            -fx-font-size: 12px;
        }
        .repro-user-text { -fx-font-size: 13px; }
        """).formatted(fontFamilies, fontSize), StandardCharsets.UTF_8);

    loadBundledFont();

    // The detail label is created once so the font can be resolved before the
    // window is shown; every case gets a fresh copy (see prepare).
    detailLabel = newDetailLabel("");
    detailHost = new StackPane(detailLabel);
    detailHost.getStyleClass().add("f-status-detail-content");
    detailHost.setAlignment(Pos.TOP_LEFT);
    detailHost.setMaxWidth(Region.USE_PREF_SIZE);
    detailScroll = new ScrollPane(detailHost);
    detailScroll.setFitToWidth(false);
    detailScroll.setFitToHeight(false);
    detailScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
    detailScroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
    detailScroll.setMaxHeight(140);
    detailBox = new VBox(detailScroll);
    detailBox.getStyleClass().add("f-status-detail");
    VBox.setMargin(detailBox, new Insets(8, 0, 10, 0));
    // FStatusRow keeps the detail block out of layout until the row is expanded.
    detailBox.setVisible(false);
    detailBox.setManaged(false);
    rowBox = new VBox(detailBox);

    Label name = new Label("bash");
    name.getStyleClass().add("f-status-row-name");
    Label argument = new Label("Get-ChildItem -Recurse | Select-Object -First 20");
    argument.getStyleClass().add("f-status-row-argument");
    HBox line = new HBox(8, name, argument);
    line.setPadding(new Insets(0, 12, 0, 12));
    rowBox.getChildren().add(0, line);

    summaryButton = new Button("Ran 1 tool · 0.4s");
    summaryButton.getStyleClass().add("repro-summary");
    summaryButton.setMaxWidth(Double.MAX_VALUE);
    summaryButton.setAlignment(Pos.CENTER_LEFT);
    summaryButton.setOnAction(event -> onSummary());

    rowsBox = new VBox();
    rowsBox.setVisible(false);
    rowsBox.setManaged(false);

    VBox group = new VBox(summaryButton, rowsBox);
    group.setSpacing(2);

    Label userText = bodyLabel = new Label(
        "展开下面的活动总行：崩溃是总行展开、子行详情首次量高时触发的。");
    userText.getStyleClass().add("repro-user-text");
    userText.setWrapText(true);
    userText.setMaxWidth(sceneWidth - 48);

    VBox message = new VBox(userText, group);
    message.setSpacing(12);

    // Extra nesting mirrors the conversation view: several VBox layers between the
    // window and the detail label, so the crash stack has the same parent chain.
    VBox messageInner = new VBox(message);
    messageInner.setPadding(new Insets(4, 0, 4, 0));
    VBox messageOuter = new VBox(messageInner);

    VBox messages = new VBox(messageOuter);
    messages.setPadding(new Insets(16));
    messages.setSpacing(12);

    ScrollPane conversation = new ScrollPane(messages);
    conversation.setFitToWidth(true);
    VBox.setVgrow(conversation, Priority.ALWAYS);

    Scene scene = new Scene(conversation, sceneWidth, 620);
    scene.getStylesheets().add(css.toUri().toString());

    stage.setScene(scene);
    stage.setTitle("JavaFX glyph-offset crash reproducer (GUI)");
  }

  /** A fresh detail Label with the exact properties of FStatusRow.detail(String). */
  private Label newDetailLabel(String text) {
    Label label = new Label(text);
    label.getStyleClass().add("f-status-detail-text");
    label.setWrapText(false);
    label.setMaxWidth(Region.USE_PREF_SIZE);
    return label;
  }

  /** Loads the application's bundled JetBrains Mono so the font resource matches. */
  private void loadBundledFont() {
    if (fontFile.isBlank()) {
      return;
    }
    Path path = Path.of(fontFile);
    if (!Files.isRegularFile(path)) {
      log("fontfile-missing " + path);
      return;
    }
    try (InputStream in = Files.newInputStream(path)) {
      Font font = Font.loadFont(in, fontSize);
      log("font-loaded " + (font == null ? "null" : font.getFamily() + "/" + font.getName())
          + " from " + path.getFileName());
    } catch (IOException error) {
      log("font-load-failed " + error);
    }
  }

  // ------------------------------------------------------------------
  // Case flow
  // ------------------------------------------------------------------

  /** Auto mode: one small step per pulse, mirroring the two clicks that crash. */
  private void tick() {
    try {
      switch (phase) {
        case 0 -> {
          if (cursor >= limit) {
            finish();
            return;
          }
          prepare(cursor);
          burstLeft = burst;
          phase = 1;
        }
        case 1 -> {
          expandGroup();
          dwellLeft = 2;
          phase = 2;
        }
        case 2 -> {
          if (--dwellLeft <= 0) {
            expandDetail();
            phase = 3;
          }
        }
        case 3 -> {
          dwellLeft = dwellFrames;
          phase = 4;
        }
        case 4 -> {
          if (--dwellLeft <= 0) {
            collapse();
            phase = 5;
          }
        }
        case 5 -> {
          if (--burstLeft > 0) {
            phase = 1;
          } else {
            phase = 6;
          }
        }
        default -> {
          cursor++;
          prepared = false;
          phase = 0;
        }
      }
    } catch (Throwable error) {
      log("HARNESS-ERROR " + error);
      error.printStackTrace();
      if (timer != null) {
        timer.stop();
      }
      Platform.exit();
    }
  }

  /** Builds the row for one case while the group is still collapsed. */
  private void prepare(int index) throws IOException {
    String text = cases.get(index);
    writeCase(index, text);
    if (coldFont) {
      clearFontCache();
    }
    bodyLabel.setText(text);
    detailLabel = newDetailLabel(text);
    detailHost.getChildren().setAll(detailLabel);
    detailBox.setVisible(false);
    detailBox.setManaged(false);
    detailExpanded = false;
    rowsBox.getChildren().setAll(rowBox);
    rowsBox.setVisible(false);
    rowsBox.setManaged(false);
    summaryButton.setText(statsText(text));
    log("PREPARE " + index + " len=" + text.length()
        + " lines=" + text.split("\n", -1).length + " preview=" + preview(text));
    prepared = true;
  }

  /** First click: reveal the tool rows; the pulse lays the summary and row out. */
  private void expandGroup() {
    if (rowsBox.isVisible()) {
      return;
    }
    rowsBox.setVisible(true);
    rowsBox.setManaged(true);
    log("EXPAND-GROUP " + cursor + " frame=" + frame);
  }

  /** Second click: reveal the multi-line detail Label for the first time. */
  private void expandDetail() {
    if (detailExpanded) {
      return;
    }
    detailBox.setVisible(true);
    detailBox.setManaged(true);
    detailExpanded = true;
    // The summary text changes on the same pulse, as it does in the application.
    summaryButton.setText(statsText(cases.get(cursor)) + " · 已展开");
    log("EXPAND-DETAIL " + cursor + " frame=" + frame
        + " font=" + detailLabel.getFont());
    if (probe) {
      // Same queries the crash stack makes, in addition to the pulse layout.
      Scene scene = stage.getScene();
      scene.getRoot().applyCss();
      detailLabel.prefWidth(-1);
      detailLabel.prefHeight(-1);
      detailHost.prefHeight(-1);
      detailScroll.applyCss();
      detailScroll.prefHeight(-1);
    }
  }

  /** Collapses both levels so the next case starts from the same first-layout state. */
  private void collapse() {
    detailBox.setVisible(false);
    detailBox.setManaged(false);
    detailExpanded = false;
    rowsBox.setVisible(false);
    rowsBox.setManaged(false);
    summaryButton.setText(statsText(cases.get(cursor)));
    log("COLLAPSE " + cursor + " frame=" + frame);
  }

  /** Localized stats line of the activity summary row (CJK, like ToolSummary). */
  private static String statsText(String text) {
    int lines = text.split("\n", -1).length;
    return "运行 3 条命令 · 读取 " + lines + " 行输出 · " + text.length() + " 字符";
  }

  /** Manual mode: click 1 opens the group, click 2 the detail, click 3 advances. */
  private void onSummary() {
    try {
      if (!prepared) {
        if (cursor >= limit) {
          log("DONE manual");
          stage.close();
          return;
        }
        prepare(cursor);
        burstLeft = burst;
      }
      if (!rowsBox.isVisible()) {
        expandGroup();
        return;
      }
      if (!detailExpanded) {
        expandDetail();
        return;
      }
      collapse();
      cursor++;
      prepared = false;
    } catch (Throwable error) {
      log("HARNESS-ERROR " + error);
      error.printStackTrace();
    }
  }

  private void finish() {
    log("DONE cases=" + (limit - startIndex) + " (no crash in this JVM)");
    if (timer != null) {
      timer.stop();
    }
    Platform.exit();
  }

  // ------------------------------------------------------------------
  // Output
  // ------------------------------------------------------------------

  private void initOutput() throws IOException {
    Files.createDirectories(outDir);
    logFile = outDir.resolve("repro.log");
    Files.writeString(logFile, "", StandardCharsets.UTF_8);
  }

  /** Persists the case text before it reaches the scene. */
  private void writeCase(int index, String text) throws IOException {
    Files.writeString(outDir.resolve("current-case.txt"), safeText(text), StandardCharsets.UTF_8);
  }

  /** Appends one line to repro.log and to stdout. */
  private void log(String line) {
    try {
      Files.writeString(logFile, safeText(line) + "\n", StandardCharsets.UTF_8,
          StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (Exception ignored) {
      // Logging must never mask the crash under investigation.
    }
    System.out.println(line);
  }

  /** Allocates junk so the GC runs during the layout pass, as it did in the app. */
  private void pressure() {
    byte[] junk = new byte[gcKilobytes * 1024];
    junk[0] = 1;
    junk[junk.length - 1] = 1;
    junkSink += junk[0] + junk[junk.length - 1] + junk.length;
  }

  /**
   * Empties the font factory caches through reflection, so the next case shapes
   * with a freshly parsed font resource (the crashing JVM had just instantiated one).
   */
  private void clearFontCache() {
    try {
      Class<?> type = Class.forName("com.sun.javafx.font.PrismFontFactory");
      Object factory = type.getMethod("getFontFactory").invoke(null);
      String[] fields = {"fontResourceMap", "compResourceMap", "fileNameToFontResourceMap"};
      for (String name : fields) {
        java.lang.reflect.Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        Object value = field.get(factory);
        if (value instanceof java.util.Map<?, ?> map) {
          map.clear();
        }
      }
    } catch (ReflectiveOperationException | RuntimeException error) {
      log("font-cache-clear-failed " + error);
    }
  }

  // ------------------------------------------------------------------
  // Command line
  // ------------------------------------------------------------------

  private boolean parse(List<String> args) {
    boolean any = false;
    try {
      for (int i = 0; i < args.size(); i++) {
        String arg = args.get(i);
        switch (arg) {
          case "--matrix" -> {
            cases.addAll(matrixCases());
            any = true;
          }
          case "--file" -> {
            cases.addAll(fileCases(Path.of(require(args, ++i, "--file"))));
            any = true;
          }
          case "--session" -> {
            cases.addAll(sessionCases(Path.of(require(args, ++i, "--session"))));
            any = true;
          }
          case "--session-detail" -> {
            List<String> detail = sessionDetailCases(
                Path.of(require(args, ++i, "--session-detail")));
            System.out.println("detail cases=" + detail.size());
            cases.addAll(detail);
            any = true;
          }
          case "--out" -> outDir = Path.of(require(args, ++i, "--out"));
          case "--start" -> startIndex = Integer.parseInt(require(args, ++i, "--start"));
          case "--count" -> count = Math.max(0, Integer.parseInt(require(args, ++i, "--count")));
          case "--burst" -> burst = Math.max(1, Integer.parseInt(require(args, ++i, "--burst")));
          case "--dwell" -> dwellFrames = Math.max(1, Integer.parseInt(require(args, ++i, "--dwell")));
          case "--width" -> sceneWidth = Double.parseDouble(require(args, ++i, "--width"));
          case "--size" -> fontSize = Double.parseDouble(require(args, ++i, "--size"));
          case "--font" -> fontFamilies = normalizeFamilies(require(args, ++i, "--font"));
          case "--fontfile" -> fontFile = require(args, ++i, "--fontfile");
          case "--raw-preview" -> rawPreview = true;
          case "--gc" -> gcKilobytes = Math.max(0, Integer.parseInt(require(args, ++i, "--gc")));
          case "--cold-font" -> coldFont = true;
          case "--probe" -> probe = true;
          case "--manual" -> manual = true;
          case "--smoothing" -> smoothing = require(args, ++i, "--smoothing");
          case "--list" -> {
            listOnly = true;
            any = true;
          }
          default -> {
            System.out.println("unknown option: " + arg);
            return false;
          }
        }
      }
    } catch (Exception error) {
      System.out.println("bad arguments: " + error);
      return false;
    }
    return any;
  }

  private static String require(List<String> args, int index, String option) {
    if (index >= args.size()) {
      throw new IllegalArgumentException(option + " needs a value");
    }
    return args.get(index);
  }

  /**
   * Quotes every family that contains a space: JavaFX CSS silently falls back to
   * the default font for an unquoted multi-word family.
   */
  private static String normalizeFamilies(String families) {
    StringBuilder out = new StringBuilder(families.length() + 8);
    for (String part : families.split(",")) {
      String family = part.trim();
      if (family.isEmpty()) {
        continue;
      }
      if (out.length() > 0) {
        out.append(", ");
      }
      if (family.indexOf(' ') >= 0 && !family.startsWith("\"")) {
        out.append('"').append(family).append('"');
      } else {
        out.append(family);
      }
    }
    return out.toString();
  }

  /** First family of the configured list, without CSS quotes. */
  private String firstFamily() {
    for (String part : fontFamilies.split(",")) {
      String family = part.trim();
      if (!family.isEmpty()) {
        return family.startsWith("\"") && family.endsWith("\"")
            ? family.substring(1, family.length() - 1) : family;
      }
    }
    return "System";
  }

  // ------------------------------------------------------------------
  // Case sources
  // ------------------------------------------------------------------

  /** Synthetic matrix: characters that are missing from the primary family. */
  private static List<String> matrixCases() {
    String esc = "\u001b";
    String cjk = "删除失败，文件仍存在";
    String emoji = "\uD83D\uDE80";
    String zwj = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";
    String combining = "e\u0301\u0301\u0301";
    String loneSurrogate = Character.toString((char) 0xD800);
    String[] prefixes = {
        esc,
        esc + "[31;1m",
        esc + "[0m",
        cjk,
        emoji,
        zwj,
        combining,
        "\u2764\uFE0F",
        "مرحبا",
        "ก\u0E33",
        "नमस्ते",
        "\u200B",
        "\u00A0",
        "┌─┬─┐",
        "\u0001",
        "\u0007",
        loneSurrogate,
    };
    String tail = "D:\\IdeaProjects\\FableCode\\app\\src\\main\\java\\com\\fablecode\\acp\\AcpClient.java";
    String[] suffixes = {"", "abc", tail, "\nabc\ndef", "\t", "\n" + tail + "\n" + tail};

    List<String> cases = new ArrayList<>();
    cases.add("Get-Location\n\n" + esc + "[32;1mPath" + esc + "[0m\n"
        + esc + "[32;1m----" + esc + "[0m\nD:\\IdeaProjects\\FableCode\n\n"
        + "{\"metadata\":{\"status\":\"completed\",\"exit\":0}}");
    cases.add("del permission_test.txt\n" + esc + "[31;1mif: " + esc + "[31;1m"
        + cjk + esc + "[0m\n" + esc + "[31;1m" + esc + "[31;1m"
        + "请检查命令名称的拼写" + esc + "[0m");
    for (String prefix : prefixes) {
      for (String suffix : suffixes) {
        cases.add(prefix + suffix);
      }
    }
    StringBuilder ansiBlock = new StringBuilder();
    for (int i = 0; i < 40; i++) {
      ansiBlock.append(esc).append("[3").append(i % 8).append(";1m")
          .append("line ").append(i).append(" 命令输出 ").append(esc).append("[0m\n");
    }
    cases.add(ansiBlock.toString());
    cases.add("a".repeat(4096));
    cases.add(cjk + "a".repeat(4096));
    cases.add((cjk + "\n").repeat(200));
    cases.add("a\r\nb\r\nc");
    cases.add("a\u0000b\u007Fc\u0085d");
    // Shapes the app produces: up to six content blocks, each clipped at 300 chars,
    // joined with "\n" by ToolGroupView before the Label is created.
    cases.add(joinBlocks(cjk + "\r\n", 6));
    cases.add(joinBlocks("$ npm run build\r\n> tsc -p .\r\nDone in 2.41s\r\n", 6));
    cases.add(joinBlocks(emoji + " build ok\r\n", 6));
    return cases;
  }

  /** Mimics AcpSessionService.contentLines + ToolGroupView's String.join("\n", ...). */
  private static String joinBlocks(String block, int blocks) {
    List<String> lines = new ArrayList<>();
    for (int i = 0; i < blocks; i++) {
      String value = block.length() > 300 ? block.substring(0, 300) : block;
      lines.add(value);
    }
    return String.join("\n", lines);
  }

  /** One case per line; {@code \n}, {@code \t}, {@code \\} and {@code \}{@code uXXXX} decode. */
  private static List<String> fileCases(Path path) throws Exception {
    List<String> cases = new ArrayList<>();
    for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
      if (line.isBlank()) {
        continue;
      }
      cases.add(unescape(line));
    }
    return cases;
  }

  /** Harvests every JSON string value from a session snapshot. */
  private static List<String> sessionCases(Path path) throws Exception {
    String json = Files.readString(path, StandardCharsets.UTF_8);
    LinkedHashSet<String> unique = new LinkedHashSet<>();
    StringBuilder current = null;
    for (int i = 0; i < json.length(); i++) {
      char ch = json.charAt(i);
      if (current == null) {
        if (ch == '"') {
          current = new StringBuilder();
        }
        continue;
      }
      if (ch == '\\' && i + 1 < json.length()) {
        char next = json.charAt(++i);
        switch (next) {
          case 'n' -> current.append('\n');
          case 'r' -> current.append('\r');
          case 't' -> current.append('\t');
          case 'b' -> current.append('\b');
          case 'f' -> current.append('\f');
          case 'u' -> {
            if (i + 4 < json.length()) {
              current.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
              i += 4;
            }
          }
          default -> current.append(next);
        }
        continue;
      }
      if (ch == '"') {
        if (current.length() >= MIN_SESSION_STRING) {
          unique.add(current.toString());
        }
        current = null;
        continue;
      }
      current.append(ch);
    }
    return new ArrayList<>(unique);
  }

  /**
   * Rebuilds the exact strings the tool rows hand to {@code FStatusRow.detail}:
   * every {@code "detailLines"} array of the session snapshot, joined with "\n".
   *
   * <p>The stored array is already what the application rendered (each line is the
   * clipped, redacted content block), so this is the closest possible replay of the
   * label that was measured when the activity group was expanded. Unlike
   * {@code --session}, nothing is guessed from unrelated JSON strings.</p>
   */
  private static List<String> sessionDetailCases(Path path) throws Exception {
    String json = Files.readString(path, StandardCharsets.UTF_8);
    List<String> cases = new ArrayList<>();
    int from = 0;
    while (true) {
      int key = json.indexOf("\"detailLines\"", from);
      if (key < 0) {
        break;
      }
      int i = skipWs(json, key + "\"detailLines\"".length());
      if (i >= json.length() || json.charAt(i) != ':') {
        from = key + 1;
        continue;
      }
      i = skipWs(json, i + 1);
      if (i >= json.length() || json.charAt(i) != '[') {
        from = i;
        continue;
      }
      i++;
      List<String> lines = new ArrayList<>();
      while (i < json.length()) {
        i = skipWs(json, i);
        if (i >= json.length()) {
          break;
        }
        char ch = json.charAt(i);
        if (ch == ']') {
          i++;
          break;
        }
        if (ch == ',') {
          i++;
          continue;
        }
        if (ch == '"') {
          StringBuilder value = new StringBuilder();
          i = readJsonString(json, i, value);
          lines.add(value.toString());
        } else {
          i++;
        }
      }
      if (!lines.isEmpty()) {
        String text = String.join("\n", lines);
        if (text.length() >= MIN_SESSION_STRING) {
          cases.add(text);
        }
      }
      from = i;
    }
    return cases;
  }

  private static int skipWs(String json, int index) {
    int i = index;
    while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
      i++;
    }
    return i;
  }

  /** Reads one JSON string starting at the opening quote; returns the index after it. */
  private static int readJsonString(String json, int start, StringBuilder out) {
    int i = start + 1;
    while (i < json.length()) {
      char ch = json.charAt(i);
      if (ch == '"') {
        return i + 1;
      }
      if (ch == '\\' && i + 1 < json.length()) {
        char next = json.charAt(++i);
        switch (next) {
          case 'n' -> out.append('\n');
          case 'r' -> out.append('\r');
          case 't' -> out.append('\t');
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'u' -> {
            if (i + 4 < json.length()) {
              out.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
              i += 4;
            }
          }
          default -> out.append(next);
        }
        i++;
        continue;
      }
      out.append(ch);
      i++;
    }
    return i;
  }

  /** Resolves escape sequences of the case file format. */
  private static String unescape(String line) {
    StringBuilder builder = new StringBuilder(line.length());
    for (int i = 0; i < line.length(); i++) {
      char ch = line.charAt(i);
      if (ch != '\\' || i + 1 >= line.length()) {
        builder.append(ch);
        continue;
      }
      char next = line.charAt(++i);
      switch (next) {
        case 'n' -> builder.append('\n');
        case 'r' -> builder.append('\r');
        case 't' -> builder.append('\t');
        case '\\' -> builder.append('\\');
        case 'u' -> {
          if (i + 4 < line.length()) {
            builder.append((char) Integer.parseInt(line.substring(i + 1, i + 5), 16));
            i += 4;
          }
        }
        default -> builder.append(next);
      }
    }
    return builder.toString();
  }

  // ------------------------------------------------------------------
  // Diagnostics
  // ------------------------------------------------------------------

  /**
   * Replaces unpaired surrogates so the text can be written as UTF-8; the
   * in-memory string handed to the layout keeps the original code units.
   */
  private static String safeText(String text) {
    StringBuilder builder = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (Character.isHighSurrogate(ch)) {
        if (i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
          builder.append(ch).append(text.charAt(++i));
        } else {
          builder.append('?');
        }
      } else if (Character.isLowSurrogate(ch)) {
        builder.append('?');
      } else {
        builder.append(ch);
      }
    }
    return builder.toString();
  }

  /**
   * First 160 characters, with control characters escaped — and, unless
   * {@code --raw-preview} is given, every non-ASCII character as {@code \\uXXXX}.
   * The trigger text itself stays in {@code current-case.txt} / {@code repro.log}'s
   * case dump; the console lines stay 7-bit so a terminal, a chat panel or a log
   * viewer cannot re-render the very glyphs that crash the toolkit.
   */
  private String preview(String text) {
    StringBuilder builder = new StringBuilder();
    for (int i = 0; i < text.length() && builder.length() < 160; i++) {
      char ch = text.charAt(i);
      if (ch < 0x20 || ch == 0x7F || (!rawPreview && ch > 0x7E)) {
        builder.append("\\u%04X".formatted((int) ch));
      } else {
        builder.append(ch);
      }
    }
    return builder.toString();
  }
}
