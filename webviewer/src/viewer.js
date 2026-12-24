import { Compartment, EditorSelection, EditorState } from "@codemirror/state";
import {
  EditorView,
  drawSelection,
  highlightActiveLine,
  highlightActiveLineGutter,
  highlightSpecialChars,
  keymap,
  lineNumbers,
} from "@codemirror/view";
import {
  defaultKeymap,
  history,
  historyKeymap,
  indentWithTab,
  redo,
  redoDepth,
  undo,
  undoDepth,
} from "@codemirror/commands";
import {
  StreamLanguage,
  bracketMatching,
  indentOnInput,
  syntaxHighlighting,
} from "@codemirror/language";
import { SearchQuery, search, setSearchQuery } from "@codemirror/search";
import { classHighlighter, highlightTree } from "@lezer/highlight";

import { javascript } from "@codemirror/lang-javascript";
import { python } from "@codemirror/lang-python";
import { json } from "@codemirror/lang-json";
import { yaml } from "@codemirror/lang-yaml";
import { markdown } from "@codemirror/lang-markdown";
import { html } from "@codemirror/lang-html";
import { css } from "@codemirror/lang-css";
import { xml } from "@codemirror/lang-xml";
import { sql } from "@codemirror/lang-sql";
import { rust } from "@codemirror/lang-rust";
import { go } from "@codemirror/lang-go";
import { cpp } from "@codemirror/lang-cpp";
import { java } from "@codemirror/lang-java";

import { shell } from "@codemirror/legacy-modes/mode/shell";
import { powerShell } from "@codemirror/legacy-modes/mode/powershell";
import { toml } from "@codemirror/legacy-modes/mode/toml";
import { properties } from "@codemirror/legacy-modes/mode/properties";
import { dockerFile } from "@codemirror/legacy-modes/mode/dockerfile";
import { diff } from "@codemirror/legacy-modes/mode/diff";
import { kotlin } from "@codemirror/legacy-modes/mode/clike";
import { nginx } from "@codemirror/legacy-modes/mode/nginx";
import { lua } from "@codemirror/legacy-modes/mode/lua";
import { cmake } from "@codemirror/legacy-modes/mode/cmake";
import { protobuf } from "@codemirror/legacy-modes/mode/protobuf";
import { ruby } from "@codemirror/legacy-modes/mode/ruby";
import { perl } from "@codemirror/legacy-modes/mode/perl";

import { Marked } from "marked";
import DOMPurify from "dompurify";

const BATCH_KEYWORDS = new Set([
  "echo", "off", "on", "set", "setlocal", "endlocal", "if", "else", "not",
  "exist", "defined", "errorlevel", "cmdextversion", "equ", "neq", "lss",
  "leq", "gtr", "geq", "for", "in", "do", "goto", "call", "exit", "pause",
  "shift", "start", "cd", "chdir", "pushd", "popd", "md", "mkdir", "rd",
  "rmdir", "del", "erase", "copy", "xcopy", "robocopy", "move", "ren",
  "rename", "type", "find", "findstr", "cls", "title", "ver", "timeout",
  "where", "taskkill", "tasklist", "sc", "net", "reg", "powershell", "cmd",
]);
const BATCH_ATOMS = new Set(["nul", "con", "prn", "aux", "eof"]);

const dosBatch = {
  name: "batch",
  startState() {
    return { sol: true, afterSet: false };
  },
  token(stream, state) {
    if (stream.sol()) {
      state.sol = true;
      state.afterSet = false;
    }
    if (stream.eatSpace()) return null;
    const atLineStart = state.sol;
    state.sol = false;

    if (atLineStart) {
      if (stream.match(/^::.*/)) return "comment";
      if (stream.match(/^rem(?=\s|$).*/i)) return "comment";
      if (stream.peek() === ":") {
        stream.next();
        stream.eatWhile(/[\w.-]/);
        return "labelName";
      }
      if (stream.eat("@")) {
        state.sol = true;
        return "meta";
      }
    }
    if (stream.match(/^rem(?=\s|$)/i)) {
      stream.skipToEnd();
      return "comment";
    }
    const ch = stream.peek();
    if (ch === '"') {
      stream.next();
      while (!stream.eol()) {
        if (stream.next() === '"') break;
      }
      return "string";
    }
    if (ch === "%") {
      if (stream.match(/^%%?~?[a-zA-Z]*[0-9*]/)) return "variable-2";
      if (stream.match(/^%[^%\s]+%/)) return "variable-2";
      if (stream.match(/^%%[a-zA-Z]/)) return "variable-2";
      stream.next();
      return "operator";
    }
    if (ch === "!" && stream.match(/^![A-Za-z_][\w.]*!/)) {
      return "variable-2";
    }
    if (ch === "/" && stream.match(/^\/[A-Za-z0-9?][\w:-]*/)) {
      return "attribute";
    }
    if (state.afterSet && /[A-Za-z_]/.test(ch || "")) {
      stream.eatWhile(/[\w.]/);
      state.afterSet = false;
      if (stream.peek() === "=") return "def";
      return null;
    }
    if (/\d/.test(ch || "") && stream.match(/^(?:0x[\da-fA-F]+|\d+)\b/)) {
      return "number";
    }
    if (/[A-Za-z_]/.test(ch || "")) {
      stream.eatWhile(/[\w.-]/);
      const word = stream.current().toLowerCase();
      if (word === "set") {
        state.afterSet = true;
        return "keyword";
      }
      if (BATCH_KEYWORDS.has(word)) return "keyword";
      if (BATCH_ATOMS.has(word)) return "atom";
      return null;
    }
    stream.next();
    return null;
  },
};

(() => {
  const MAX_SEARCH_MATCHES = 10000;
  const MAX_FENCE_HIGHLIGHT_CHARS = 65536;

  const editorRoot = document.getElementById("editor-root");
  const markdownRoot = document.getElementById("markdown-root");

  const readOnlyCompartment = new Compartment();
  const wrapCompartment = new Compartment();
  const languageCompartment = new Compartment();

  let bridgeToken = "";
  let view = null;
  let cleanDoc = null;
  // Which save of the host wrote cleanDoc. A report says what it was compared with.
  let savedCount = 0;
  let currentMode = "code"; // "code" | "edit" | "markdown"
  let currentFilename = "";
  let currentWrap = true;
  let editableAllowed = true;
  // Increments on every (re)load so a slow large-document fetch never overwrites a newer document.
  let loadSeq = 0;

  // Search state
  let searchQueryText = "";
  let cmMatches = [];
  let cmActiveIndex = -1;
  let mdMarks = [];
  let mdActiveIndex = -1;

  function bridge() {
    return typeof window.MokeBridge !== "undefined" ? window.MokeBridge : null;
  }

  function escapeHtml(str) {
    return str
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function streamLang(modeObj) {
    return modeObj ? StreamLanguage.define(modeObj) : null;
  }

  function languageForFence(tag) {
    const t = (tag || "").trim().toLowerCase().split(/\s+/)[0];
    switch (t) {
      case "js":
      case "javascript":
      case "mjs":
      case "cjs":
        return javascript();
      case "jsx":
        return javascript({ jsx: true });
      case "ts":
      case "typescript":
      case "mts":
      case "cts":
        return javascript({ typescript: true });
      case "tsx":
        return javascript({ jsx: true, typescript: true });
      case "py":
      case "python":
        return python();
      case "json":
      case "jsonc":
      case "jsonl":
        return json();
      case "yaml":
      case "yml":
        return yaml();
      case "md":
      case "markdown":
        return markdown();
      case "html":
      case "htm":
      case "vue":
      case "svelte":
        return html();
      case "css":
      case "scss":
      case "less":
        return css();
      case "xml":
      case "svg":
      case "plist":
        return xml();
      case "sql":
        return sql();
      case "rs":
      case "rust":
        return rust();
      case "go":
      case "golang":
        return go();
      case "c":
      case "h":
      case "cc":
      case "cpp":
      case "c++":
      case "cxx":
      case "hpp":
        return cpp();
      case "java":
      case "gradle":
      case "groovy":
        return java();
      case "kt":
      case "kts":
      case "kotlin":
        return streamLang(kotlin);
      case "sh":
      case "bash":
      case "zsh":
      case "shell":
      case "console":
        return streamLang(shell);
      case "bat":
      case "cmd":
      case "btm":
      case "batch":
      case "dosbatch":
        return streamLang(dosBatch);
      case "ps1":
      case "psm1":
      case "psd1":
      case "powershell":
      case "pwsh":
        return streamLang(powerShell);
      case "nginx":
      case "nginxconf":
        return streamLang(nginx);
      case "lua":
        return streamLang(lua);
      case "cmake":
        return streamLang(cmake);
      case "proto":
      case "protobuf":
        return streamLang(protobuf);
      case "rb":
      case "rake":
      case "gemspec":
      case "ruby":
        return streamLang(ruby);
      case "pl":
      case "pm":
      case "perl":
        return streamLang(perl);
      case "toml":
        return streamLang(toml);
      case "ini":
      case "conf":
      case "cfg":
      case "properties":
      case "dotenv":
      case "env":
        return streamLang(properties);
      case "dockerfile":
      case "docker":
        return streamLang(dockerFile);
      case "diff":
      case "patch":
        return streamLang(diff);
      default:
        return null;
    }
  }

  function resolveLanguageExtension(filename) {
    const raw = filename || "";
    const lowerPath = raw.toLowerCase();
    const base = raw.split("/").pop() || "";
    const lower = base.toLowerCase();

    if (
      lower === "dockerfile" ||
      lower === "containerfile" ||
      lower.startsWith("dockerfile.") ||
      lower.startsWith("containerfile.")
    ) {
      const ext = streamLang(dockerFile);
      return ext ? [ext] : [];
    }
    if (
      lower === "nginx.conf" ||
      lower === "mime.types" ||
      lower.endsWith(".nginx") ||
      lower.endsWith(".nginx.conf") ||
      lower.endsWith(".vhost") ||
      lowerPath.includes("/nginx/")
    ) {
      const ext = streamLang(nginx);
      return ext ? [ext] : [];
    }
    if (lower === "cmakelists.txt") {
      const ext = streamLang(cmake);
      return ext ? [ext] : [];
    }
    if (lower === "gemfile" || lower === "rakefile" || lower === "vagrantfile") {
      const ext = streamLang(ruby);
      return ext ? [ext] : [];
    }
    if (
      lower === "makefile" ||
      lower === "gnumakefile" ||
      lower === ".bashrc" ||
      lower === ".bash_profile" ||
      lower === ".profile" ||
      lower === ".zshrc" ||
      lower === ".zprofile" ||
      lower === ".shrc"
    ) {
      const ext = streamLang(shell);
      return ext ? [ext] : [];
    }
    if (
      lower === ".env" ||
      lower.startsWith(".env.") ||
      lower === ".gitignore" ||
      lower === ".dockerignore" ||
      lower === ".gitconfig" ||
      lower === ".editorconfig"
    ) {
      const ext = streamLang(properties);
      return ext ? [ext] : [];
    }
    if (lower === "cargo.lock") {
      const ext = streamLang(toml);
      return ext ? [ext] : [];
    }

    const dotIdx = lower.lastIndexOf(".");
    if (dotIdx <= 0) return [];
    const extName = lower.slice(dotIdx + 1);
    const support = languageForFence(extName);
    if (support) return [support];

    switch (extName) {
      case "service":
      case "socket":
      case "timer":
      case "target":
      case "mount":
      case "cnf": {
        const prop = streamLang(properties);
        return prop ? [prop] : [];
      }
      case "ksh":
      case "ash":
      case "fish": {
        const sh = streamLang(shell);
        return sh ? [sh] : [];
      }
      default:
        return [];
    }
  }

  function highlightFenceHtml(code, lang) {
    if (!code || code.length > MAX_FENCE_HIGHLIGHT_CHARS) {
      return escapeHtml(code || "");
    }
    const support = languageForFence(lang);
    const parser = support && (support.language ? support.language.parser : support.parser);
    if (!parser) {
      return escapeHtml(code);
    }
    try {
      const tree = parser.parse(code);
      let out = "";
      let pos = 0;
      highlightTree(tree, classHighlighter, (from, to, classes) => {
        if (from > pos) {
          out += escapeHtml(code.slice(pos, from));
        }
        out += `<span class="${escapeHtml(classes)}">${escapeHtml(code.slice(from, to))}</span>`;
        pos = to;
      });
      if (pos < code.length) {
        out += escapeHtml(code.slice(pos));
      }
      return out;
    } catch (_) {
      return escapeHtml(code);
    }
  }

  const markedInstance = new Marked({
    gfm: true,
    breaks: false,
    renderer: {
      code({ text, lang }) {
        const highlighted = highlightFenceHtml(text, lang || "");
        return `<pre><code>${highlighted}</code></pre>\n`;
      },
      table(token) {
        let headerHtml = "";
        for (const cell of token.header) {
          const align = cell.align ? ` align="${escapeHtml(cell.align)}"` : "";
          headerHtml += `<th${align}>${this.parser.parseInline(cell.tokens)}</th>`;
        }
        let bodyHtml = "";
        for (const row of token.rows) {
          let rowHtml = "";
          for (const cell of row) {
            const align = cell.align ? ` align="${escapeHtml(cell.align)}"` : "";
            rowHtml += `<td${align}>${this.parser.parseInline(cell.tokens)}</td>`;
          }
          bodyHtml += `<tr>${rowHtml}</tr>`;
        }
        return `<div class="table-wrap"><table><thead><tr>${headerHtml}</tr></thead>${
          bodyHtml ? `<tbody>${bodyHtml}</tbody>` : ""
        }</table></div>\n`;
      },
    },
  });

  function renderMarkdown(markdownText) {
    const raw = markedInstance.parse(markdownText || "");
    const clean = DOMPurify.sanitize(raw, {
      USE_PROFILES: { html: true },
      FORBID_TAGS: [
        "script",
        "iframe",
        "object",
        "embed",
        "form",
        "base",
        "meta",
        "link",
        "style",
        "audio",
        "video",
      ],
      FORBID_ATTR: ["style"],
    });
    markdownRoot.innerHTML = `<div class="markdown-inner">${clean}</div>`;
    const inputs = markdownRoot.querySelectorAll("input");
    for (const input of inputs) {
      input.disabled = true;
    }
  }

  markdownRoot.addEventListener("click", (ev) => {
    const anchor = ev.target && ev.target.closest ? ev.target.closest("a") : null;
    if (!anchor) return;
    ev.preventDefault();
    const href = anchor.getAttribute("href") || "";
    if (!href) return;
    if (href.startsWith("#")) {
      const id = decodeURIComponent(href.slice(1));
      if (!id) return;
      const target =
        markdownRoot.querySelector(`[id="${CSS.escape(id)}"]`) ||
        Array.from(markdownRoot.querySelectorAll("h1,h2,h3,h4,h5,h6")).find(
          (h) =>
            h.textContent
              .trim()
              .toLowerCase()
              .replace(/[^\w\u4e00-\u9fff -]/g, "")
              .replace(/\s+/g, "-") === id.toLowerCase()
        );
      if (target) target.scrollIntoView({ behavior: "smooth", block: "start" });
      return;
    }
    if (/^https?:\/\//i.test(href)) {
      const b = bridge();
      if (b && bridgeToken) {
        b.onLinkClicked(bridgeToken, href);
      }
    }
  });

  function reportEditorState() {
    const b = bridge();
    if (!b || !bridgeToken || !view || !cleanDoc) return;
    const dirty = !view.state.doc.eq(cleanDoc);
    const canUndo = undoDepth(view.state) > 0;
    const canRedo = redoDepth(view.state) > 0;
    b.onEditorState(bridgeToken, savedCount, dirty, canUndo, canRedo);
  }

  function reportSearchState(current, total) {
    const b = bridge();
    if (!b || !bridgeToken) return;
    b.onSearchState(bridgeToken, current, total);
  }

  function readOnlyExtension(isEditable) {
    return [
      EditorState.readOnly.of(!isEditable),
      EditorView.editable.of(isEditable),
    ];
  }

  /**
   * Large read-only documents are fetched from the same origin and decoded here, inside the
   * renderer process, so the host never holds the whole text. Small documents use the bridge.
   */
  async function fetchDocument(options) {
    const res = await fetch(options.docUrl, { cache: "no-store" });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const buf = await res.arrayBuffer();
    return new TextDecoder(options.docEncoding || "utf-8").decode(buf);
  }

  function readBridgeDocument() {
    const b = bridge();
    return b && bridgeToken ? String(b.readDocument(bridgeToken) ?? "") : "";
  }

  function mountDocument(docText) {
    const state = createEditorState(docText, currentFilename, currentMode === "edit", currentWrap);
    cleanDoc = state.doc;
    if (view) {
      view.setState(state);
    } else {
      view = new EditorView({ state, parent: editorRoot });
    }
    if (currentMode === "markdown") {
      renderMarkdown(docText);
    }
    applyPaneVisibility(currentMode);
    reportEditorState();
    if (searchQueryText) {
      window.MokeViewer.setSearch(searchQueryText);
    }
  }

  function loadDocument(options) {
    const seq = ++loadSeq;
    if (!options.docUrl) {
      mountDocument(readBridgeDocument());
      return;
    }
    fetchDocument(options).then(
      (text) => {
        if (seq === loadSeq) mountDocument(text);
      },
      () => {
        // Never present a failed load as an empty file: the host shows an error card instead.
        if (seq !== loadSeq) return;
        const b = bridge();
        if (b && bridgeToken) b.onDocumentLoadFailed(bridgeToken);
      }
    );
  }

  function applyOptions(options) {
    if (typeof options.filename === "string") currentFilename = options.filename;
    if (typeof options.wrap === "boolean") currentWrap = options.wrap;
    if (typeof options.editable === "boolean") editableAllowed = options.editable;
    if (typeof options.savedCount === "number") savedCount = options.savedCount;
    if (options.mode) currentMode = options.mode;
    if (currentMode === "edit" && !editableAllowed) currentMode = "code";
  }

  function createEditorState(docText, filename, isEditable, wrap) {
    return EditorState.create({
      doc: docText,
      extensions: [
        lineNumbers(),
        highlightSpecialChars(),
        history(),
        drawSelection(),
        indentOnInput(),
        bracketMatching(),
        highlightActiveLine(),
        highlightActiveLineGutter(),
        syntaxHighlighting(classHighlighter),
        search(),
        keymap.of([indentWithTab, ...defaultKeymap, ...historyKeymap]),
        readOnlyCompartment.of(readOnlyExtension(isEditable)),
        wrapCompartment.of(wrap ? EditorView.lineWrapping : []),
        languageCompartment.of(resolveLanguageExtension(filename)),
        EditorView.updateListener.of((update) => {
          if (update.docChanged || update.transactions.some((tr) => tr.isUserEvent("undo") || tr.isUserEvent("redo"))) {
            reportEditorState();
            if (update.docChanged && searchQueryText && currentMode !== "markdown") {
              recomputeCmSearch(false);
            }
          }
        }),
      ],
    });
  }

  let appliedFontKey = "";

  const CODE_PALETTE_PROPS = [
    ["--moke-code-bg", "bg"],
    ["--moke-code-pre-bg", "preBg"],
    ["--moke-code-ink", "fg"],
    ["--moke-code-gutter", "gutter"],
    ["--moke-code-comment", "comment"],
    ["--moke-code-active-line", "activeLine"],
    ["--moke-code-lifted", "lifted"],
    ["--moke-code-hairline", "hairline"],
    ["--moke-code-outline", "outline"],
    ["--moke-code-match-bg", "matchBg"],
    ["--moke-syn-keyword", "keyword"],
    ["--moke-syn-string", "string"],
    ["--moke-syn-number", "number"],
    ["--moke-syn-type", "type"],
    ["--moke-syn-func", "func"],
    ["--moke-syn-inserted", "inserted"],
    ["--moke-syn-deleted", "deleted"],
  ];

  function applyTheme(theme) {
    const normalized = theme === "light" ? "light" : "dark";
    document.documentElement.dataset.theme = normalized;
  }

  /** The colours of the page around it, which the style sheet only knows for one tone. */
  function applyGround(ground) {
    const rootStyle = document.documentElement.style;
    for (const name of ["bg", "surface", "surface-low", "control", "lifted", "hairline", "outline", "ink", "muted"]) {
      const val = ground && ground[name];
      if (typeof val === "string" && val) rootStyle.setProperty(`--moke-${name}`, val);
      else rootStyle.removeProperty(`--moke-${name}`);
    }
  }

  function applyFonts(primaryFontId, fallbackFontId) {
    const primary = typeof primaryFontId === "string" && primaryFontId ? primaryFontId : "jetbrains_mono";
    const fallback = typeof fallbackFontId === "string" ? fallbackFontId : "";
    const key = `${primary}|${fallback}`;
    if (key === appliedFontKey) return;
    appliedFontKey = key;

    let styleEl = document.getElementById("moke-dynamic-fonts");
    if (!styleEl) {
      styleEl = document.createElement("style");
      styleEl.id = "moke-dynamic-fonts";
      document.head.appendChild(styleEl);
    }
    const pVer = encodeURIComponent(primary);
    let cssText = `@font-face { font-family: 'MokePrimary'; src: url('https://viewer.moke.invalid/fonts/primary.ttf?v=${pVer}'); font-weight: 100 900; font-style: normal; font-display: swap; }\n`;
    const stack = ["'MokePrimary'"];
    if (fallback) {
      const fVer = encodeURIComponent(fallback);
      cssText += `@font-face { font-family: 'MokeFallback'; src: url('https://viewer.moke.invalid/fonts/fallback.ttf?v=${fVer}'); font-weight: 100 900; font-style: normal; font-display: swap; }\n`;
      stack.push("'MokeFallback'");
    }
    stack.push("'MokeMono'", "ui-monospace", "monospace");
    styleEl.textContent = cssText;
    document.documentElement.style.setProperty("--moke-code-font", stack.join(", "));
    if (document.fonts && document.fonts.ready) {
      document.fonts.ready.then(() => {
        if (view) view.requestMeasure();
      });
    }
  }

  function applyCodePalette(palette) {
    const rootStyle = document.documentElement.style;
    if (palette && typeof palette === "object") {
      for (const [cssVar, field] of CODE_PALETTE_PROPS) {
        const val = palette[field];
        if (typeof val === "string" && val) {
          rootStyle.setProperty(cssVar, val);
        } else {
          rootStyle.removeProperty(cssVar);
        }
      }
    } else {
      for (const [cssVar] of CODE_PALETTE_PROPS) {
        rootStyle.removeProperty(cssVar);
      }
    }
  }

  function applyAppearance(appearance, fallbackTheme) {
    if (appearance && typeof appearance === "object") {
      applyTheme(appearance.theme || fallbackTheme || "dark");
      applyGround(appearance.ground || null);
      applyFonts(appearance.primaryFontId, appearance.fallbackFontId);
      applyCodePalette(appearance.palette || null);
    } else if (fallbackTheme) {
      applyTheme(fallbackTheme);
    }
  }

  function applyPaneVisibility(mode) {
    const isEditable = mode === "edit" && editableAllowed;
    document.body.dataset.editable = isEditable ? "true" : "false";
    if (mode === "markdown") {
      editorRoot.classList.add("hidden");
      markdownRoot.classList.remove("hidden");
    } else {
      markdownRoot.classList.add("hidden");
      editorRoot.classList.remove("hidden");
    }
  }

  function clearMarkdownMarks() {
    if (mdMarks.length === 0) {
      const existing = markdownRoot.querySelectorAll("mark.moke-md-match");
      if (existing.length === 0) return;
    }
    const marks = markdownRoot.querySelectorAll("mark.moke-md-match");
    for (const mark of marks) {
      const parent = mark.parentNode;
      if (!parent) continue;
      parent.replaceChild(document.createTextNode(mark.textContent || ""), mark);
      parent.normalize();
    }
    mdMarks = [];
    mdActiveIndex = -1;
  }

  function escapeRegExp(str) {
    return str.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  }

  function recomputeMarkdownSearch(scrollToMatch) {
    clearMarkdownMarks();
    const q = searchQueryText;
    if (!q) {
      reportSearchState(0, 0);
      return;
    }
    const matcher = new RegExp(escapeRegExp(q), "gi");
    const walker = document.createTreeWalker(markdownRoot, NodeFilter.SHOW_TEXT, null);
    const textNodes = [];
    let node;
    while ((node = walker.nextNode())) {
      if (node.nodeValue) {
        matcher.lastIndex = 0;
        if (matcher.test(node.nodeValue)) {
          textNodes.push(node);
        }
      }
    }
    const created = [];
    for (const textNode of textNodes) {
      if (created.length >= MAX_SEARCH_MATCHES) break;
      const text = textNode.nodeValue || "";
      matcher.lastIndex = 0;
      let idx = 0;
      let m;
      const frag = document.createDocumentFragment();
      while ((m = matcher.exec(text)) !== null && created.length < MAX_SEARCH_MATCHES) {
        const matchIdx = m.index;
        const matchLen = m[0].length;
        if (matchLen === 0) break;
        if (matchIdx > idx) {
          frag.appendChild(document.createTextNode(text.slice(idx, matchIdx)));
        }
        const mark = document.createElement("mark");
        mark.className = "moke-md-match";
        mark.textContent = m[0];
        frag.appendChild(mark);
        created.push(mark);
        idx = matchIdx + matchLen;
      }
      if (idx < text.length) {
        frag.appendChild(document.createTextNode(text.slice(idx)));
      }
      if (textNode.parentNode) {
        textNode.parentNode.replaceChild(frag, textNode);
      }
    }
    mdMarks = created;
    if (mdMarks.length === 0) {
      mdActiveIndex = -1;
      reportSearchState(0, 0);
      return;
    }
    mdActiveIndex = 0;
    mdMarks[0].classList.add("active");
    if (scrollToMatch) {
      mdMarks[0].scrollIntoView({ block: "center" });
    }
    reportSearchState(1, mdMarks.length);
  }

  function recomputeCmSearch(scrollToMatch) {
    if (!view) return;
    const q = searchQueryText;
    const sq = new SearchQuery({ search: q, caseSensitive: false });
    view.dispatch({ effects: setSearchQuery.of(sq) });
    cmMatches = [];
    cmActiveIndex = -1;
    if (!q || !sq.valid) {
      reportSearchState(0, 0);
      return;
    }
    const cursor = sq.getCursor(view.state.doc);
    let next = cursor.next();
    while (!next.done && cmMatches.length < MAX_SEARCH_MATCHES) {
      cmMatches.push({ from: next.value.from, to: next.value.to });
      next = cursor.next();
    }
    if (cmMatches.length === 0) {
      reportSearchState(0, 0);
      return;
    }
    const anchorPos = view.state.selection.main.from;
    let pick = cmMatches.findIndex((m) => m.from >= anchorPos);
    if (pick < 0) pick = 0;
    cmActiveIndex = pick;
    if (scrollToMatch) {
      const m = cmMatches[cmActiveIndex];
      view.dispatch({
        selection: EditorSelection.single(m.from, m.to),
        effects: EditorView.scrollIntoView(m.from, { y: "center" }),
      });
    }
    reportSearchState(cmActiveIndex + 1, cmMatches.length);
  }

  function stepSearch(delta) {
    if (!searchQueryText) return;
    if (currentMode === "markdown") {
      if (mdMarks.length === 0) return;
      if (mdActiveIndex >= 0 && mdMarks[mdActiveIndex]) {
        mdMarks[mdActiveIndex].classList.remove("active");
      }
      mdActiveIndex = (mdActiveIndex + delta + mdMarks.length) % mdMarks.length;
      const active = mdMarks[mdActiveIndex];
      active.classList.add("active");
      active.scrollIntoView({ block: "center" });
      reportSearchState(mdActiveIndex + 1, mdMarks.length);
    } else if (view && cmMatches.length > 0) {
      cmActiveIndex = (cmActiveIndex + delta + cmMatches.length) % cmMatches.length;
      const m = cmMatches[cmActiveIndex];
      view.dispatch({
        selection: EditorSelection.single(m.from, m.to),
        effects: EditorView.scrollIntoView(m.from, { y: "center" }),
      });
      reportSearchState(cmActiveIndex + 1, cmMatches.length);
    }
  }

  if (window.visualViewport) {
    window.visualViewport.addEventListener("resize", () => {
      if (!view || currentMode !== "edit" || !view.hasFocus) return;
      view.requestMeasure();
      requestAnimationFrame(() => {
        if (view && view.hasFocus) {
          view.dispatch({
            effects: EditorView.scrollIntoView(view.state.selection.main.head, { y: "nearest" }),
          });
        }
      });
    });
  }

  window.MokeViewer = {
    init(token, options = {}) {
      bridgeToken = token || "";
      applyAppearance(options.appearance, options.theme || "dark");
      currentFilename = "";
      currentWrap = true;
      editableAllowed = true;
      currentMode = "code";
      applyOptions(options);
      if (view) {
        view.destroy();
        view = null;
      }
      loadDocument(options);
    },

    reloadDocument(options = {}) {
      if (!bridgeToken) return;
      if (options.appearance || options.theme) {
        applyAppearance(options.appearance, options.theme);
      }
      applyOptions(options);
      loadDocument(options);
    },

    setMode(mode) {
      const target = mode === "edit" && !editableAllowed ? "code" : mode;
      if (!view) {
        // Still loading: the mode is applied when the document mounts.
        currentMode = target;
        return;
      }
      if (target === currentMode) return;
      const prevMode = currentMode;
      currentMode = target;
      const isEditable = target === "edit";

      if (target === "markdown") {
        renderMarkdown(view.state.doc.toString());
        applyPaneVisibility("markdown");
        if (searchQueryText) recomputeMarkdownSearch(false);
        return;
      }

      const savedScrollTop = view.scrollDOM.scrollTop;
      applyPaneVisibility(target);
      view.dispatch({
        effects: readOnlyCompartment.reconfigure(readOnlyExtension(isEditable)),
      });
      view.requestMeasure();

      if (isEditable && prevMode !== "edit") {
        // Place cursor near visible top if still at document start while scrolled down, so focus never jumps back to line 1.
        if (savedScrollTop > 24 && view.state.selection.main.empty && view.state.selection.main.head === 0) {
          const topBlock = view.lineBlockAtHeight(savedScrollTop + 16);
          view.dispatch({ selection: EditorSelection.cursor(topBlock.from) });
        }
        view.scrollDOM.scrollTop = savedScrollTop;
        view.focus({ preventScroll: true });
      }
      if (searchQueryText) {
        recomputeCmSearch(false);
      }
    },

    discardEdits(targetMode) {
      if (!view || !cleanDoc) return;
      const cleanText = cleanDoc.toString();
      const mode = targetMode || "code";
      currentMode = mode;
      const nextState = createEditorState(cleanText, currentFilename, mode === "edit" && editableAllowed, currentWrap);
      cleanDoc = nextState.doc;
      view.setState(nextState);
      if (mode === "markdown") {
        renderMarkdown(cleanText);
      }
      applyPaneVisibility(mode);
      reportEditorState();
      if (searchQueryText) {
        this.setSearch(searchQueryText);
      }
    },

    /**
     * The host now holds what save number [count] wrote. That is what edits are compared with and discarded to;
     * the document may already be ahead of it and keeps its own content and history. Only when it is exactly that
     * text does editing end here, in the same step, so that nothing typed meanwhile is left behind.
     */
    markSaved(targetMode, count) {
      if (!view) return;
      cleanDoc = view.state.toText(readBridgeDocument());
      savedCount = count;
      // Input that is on the page but not in the document yet enters it right after any update.
      view.dispatch({});
      Promise.resolve().then(() => {
        const shown = currentMode === "edit" && !view.composing && view.state.doc.eq(cleanDoc);
        if (shown) this.setMode(targetMode);
        reportEditorState();
        const b = bridge();
        if (shown && b) b.onSavedShown(bridgeToken, count);
      });
    },

    requestSave() {
      const b = bridge();
      if (!b || !bridgeToken || !view) return;
      b.submitSave(bridgeToken, view.state.doc.toString());
    },

    undo() {
      if (!view || currentMode !== "edit") return;
      undo(view);
      reportEditorState();
    },

    redo() {
      if (!view || currentMode !== "edit") return;
      redo(view);
      reportEditorState();
    },

    setWrap(wrap) {
      currentWrap = !!wrap;
      if (!view) return;
      view.dispatch({
        effects: wrapCompartment.reconfigure(currentWrap ? EditorView.lineWrapping : []),
      });
    },

    setTheme(theme) {
      applyTheme(theme);
    },

    setAppearance(appearance) {
      applyAppearance(appearance, appearance && appearance.theme);
      if (view) {
        view.requestMeasure();
      }
    },

    setSearch(query) {
      searchQueryText = typeof query === "string" ? query : "";
      if (!searchQueryText) {
        clearMarkdownMarks();
        if (view) {
          view.dispatch({ effects: setSearchQuery.of(new SearchQuery({ search: "" })) });
        }
        cmMatches = [];
        cmActiveIndex = -1;
        reportSearchState(0, 0);
        return;
      }
      if (currentMode === "markdown") {
        recomputeMarkdownSearch(true);
      } else {
        recomputeCmSearch(true);
      }
    },

    findNext() {
      stepSearch(1);
    },

    findPrev() {
      stepSearch(-1);
    },

    scrollToEdge(toEnd) {
      if (currentMode === "markdown") {
        const top = toEnd ? document.documentElement.scrollHeight : 0;
        window.scrollTo(0, top);
        markdownRoot.scrollTop = toEnd ? markdownRoot.scrollHeight : 0;
        return;
      }
      if (!view) return;
      const pos = toEnd ? view.state.doc.length : 0;
      view.dispatch({
        selection: EditorSelection.cursor(pos),
        effects: EditorView.scrollIntoView(pos, { y: toEnd ? "end" : "start" }),
      });
    },
  };
})();
