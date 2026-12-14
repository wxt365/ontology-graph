import { useEffect, useMemo, useRef, useState } from "react";
import { Compartment, EditorState, Prec } from "@codemirror/state";
import {
  EditorView,
  keymap,
  lineNumbers,
  highlightActiveLineGutter,
  highlightSpecialChars,
  drawSelection,
  tooltips,
} from "@codemirror/view";
import { defaultKeymap, history, historyKeymap } from "@codemirror/commands";
import {
  StreamLanguage,
  HighlightStyle,
  syntaxHighlighting,
  bracketMatching,
} from "@codemirror/language";
import { tags } from "@lezer/highlight";
import {
  autocompletion,
  acceptCompletion,
  closeCompletion,
  startCompletion,
  closeBrackets,
  closeBracketsKeymap,
} from "@codemirror/autocomplete";
import { api, parameters } from "../model/client";
import type { Published, VersionModel } from "../model/types";
import {
  completionCatalog,
  cypherCompletions,
  cypherKeywords,
  cypherFunctions,
} from "../model/cypher-completion.mjs";

const keywords = new Set(cypherKeywords.flatMap((word) => word.split(" "))),
  functions = new Set(cypherFunctions.map((word) => word.toUpperCase()));
const language = StreamLanguage.define({
  startState: () => ({ quote: "" }),
  token(stream, state) {
    if (stream.eatSpace()) return null;
    if (state.quote) {
      let escaped = false,
        ch;
      while ((ch = stream.next()) != null) {
        if (ch === state.quote && !escaped) {
          state.quote = "";
          break;
        }
        escaped = ch === "\\" && !escaped;
      }
      return "string";
    }
    if (stream.eat("'")) {
      state.quote = "'";
      return "string";
    }
    if (stream.match(/^\$[A-Za-z_][A-Za-z_0-9]*/))
      return "variableName.special";
    if (stream.match(/^-?\d+(?:\.\d+)?/)) return "number";
    if (stream.match(/^[A-Za-z_][A-Za-z_0-9]*/)) {
      const word = stream.current().toUpperCase();
      return keywords.has(word)
        ? "keyword"
        : functions.has(word)
          ? "variableName.standard"
          : "variableName";
    }
    stream.next();
    return "punctuation";
  },
  languageData: { closeBrackets: { brackets: ["(", "[", "{", "'"] } },
});
const highlighting = HighlightStyle.define([
  { tag: tags.keyword, color: "#165c91", fontWeight: "600" },
  { tag: tags.string, color: "#986129" },
  { tag: tags.number, color: "#7b479a" },
  { tag: tags.standard(tags.variableName), color: "#126e65" },
  { tag: tags.special(tags.variableName), color: "#7b479a" },
]);

type Props = {
  graph: string;
  value: string;
  parameterText: string;
  disabled: boolean;
  canExecute: boolean;
  onChange: (value: string) => void;
  onExecute: (value: string) => void;
};

/** 编辑器只读取已发布版本补全；回调经ref保持最新，异步元数据不得改写查询文本。 */
export function CypherEditor(props: Props) {
  const host = useRef<HTMLDivElement>(null),
    view = useRef<EditorView | null>(null),
    latest = useRef(props);
  latest.current = props;
  const readOnly = useRef(new Compartment());
  const createState = useRef<(value: string) => EditorState>(null);
  const [metadata, setMetadata] = useState<{
    graph: string;
    version: string;
    catalog: ReturnType<typeof completionCatalog>;
  } | null>(null);
  const [notice, setNotice] = useState("正在读取补全映射"),
    [loading, setLoading] = useState(false),
    [refresh, setRefresh] = useState(0);
  const parameterNames = useMemo(() => {
    try {
      return Object.keys(parameters(props.parameterText));
    } catch {
      return [];
    }
  }, [props.parameterText]);
  const completionData = useRef({
    catalog: completionCatalog(null),
    parameterNames,
  });
  completionData.current = {
    catalog:
      metadata?.graph === props.graph
        ? metadata.catalog
        : completionCatalog(null),
    parameterNames,
  };
  useEffect(() => {
    let active = true;
    setMetadata(null);
    setLoading(true);
    setNotice("正在读取补全映射");
    const graph = props.graph;
    void (async () => {
      try {
        const published = await api<Published>(
          `/graphs/${encodeURIComponent(graph)}/schema`,
        );
        if (!active) return;
        setMetadata({
          graph,
          version: String(published.version),
          catalog: completionCatalog(published.schema),
        });
        setNotice(`补全基于已发布 version ${published.version}`);
        try {
          const model = await api<VersionModel>(
            `/workbench/api/graphs/${encodeURIComponent(graph)}/versions/${published.version}/model`,
          );
          if (!active) return;
          if (String(model.version) !== String(published.version))
            throw new Error("补全模型版本不一致");
          setMetadata({
            graph,
            version: String(published.version),
            catalog: completionCatalog(published.schema, model.content.editor),
          });
        } catch {
          if (active)
            setNotice(
              `补全基于已发布 version ${published.version} · 中文说明暂不可用`,
            );
        }
      } catch {
        if (active) setNotice("映射读取失败或尚未发布，当前仅补全语法和参数");
      } finally {
        if (active) setLoading(false);
      }
    })();
    return () => {
      active = false;
    };
  }, [props.graph, refresh]);
  useEffect(() => {
    if (view.current) closeCompletion(view.current);
  }, [metadata, parameterNames]);
  useEffect(() => {
    if (!host.current) return;
    const locked = () => [
      EditorState.readOnly.of(latest.current.disabled),
      EditorView.editable.of(!latest.current.disabled),
    ];
    const execute = () => {
      if (latest.current.canExecute && !latest.current.disabled) {
        if (view.current) closeCompletion(view.current);
        latest.current.onExecute(
          view.current?.state.doc.toString() ?? latest.current.value,
        );
      }
      return true;
    };
    const extensions = [
      lineNumbers(),
      highlightActiveLineGutter(),
      highlightSpecialChars(),
      drawSelection(),
      history(),
      bracketMatching(),
      closeBrackets(),
      language,
      syntaxHighlighting(highlighting),
      EditorView.contentAttributes.of({
        "aria-label": "Cypher 查询",
        "aria-multiline": "true",
        spellcheck: "false",
        autocapitalize: "off",
        autocorrect: "off",
      }),
      readOnly.current.of(locked()),
      Prec.highest(
        keymap.of([
          { key: "Mod-Enter", run: execute },
          { key: "Ctrl-Enter", run: execute },
          { key: "Tab", run: acceptCompletion },
        ]),
      ),
      keymap.of([...closeBracketsKeymap, ...defaultKeymap, ...historyKeymap]),
      autocompletion({
        override: [
          (context) => {
            if (context.state.readOnly) return null;
            const data = completionData.current;
            return cypherCompletions(
              context.state.doc.toString(),
              context.pos,
              data.catalog,
              data.parameterNames,
              context.explicit,
            );
          },
        ],
        maxRenderedOptions: 40,
        activateOnTyping: true,
      }),
      tooltips({ position: "fixed" }),
      EditorView.updateListener.of((update) => {
        if (update.docChanged)
          latest.current.onChange(update.state.doc.toString());
      }),
    ];
    // compartment只注册一次；外部载入文档时重建状态，避免旧查询的撤销历史污染新载入内容。
    createState.current = (value) =>
      EditorState.create({ doc: value, extensions });
    const editor = new EditorView({
      state: createState.current(latest.current.value),
      parent: host.current,
    });
    view.current = editor;
    return () => {
      editor.destroy();
      view.current = null;
      createState.current = null;
    };
  }, []);
  useEffect(() => {
    const editor = view.current;
    if (
      editor &&
      editor.state.doc.toString() !== props.value &&
      createState.current
    ) {
      editor.setState(createState.current(props.value));
      editor.dispatch({
        effects: readOnly.current.reconfigure([
          EditorState.readOnly.of(props.disabled),
          EditorView.editable.of(!props.disabled),
        ]),
      });
    }
  }, [props.value]);
  useEffect(() => {
    const editor = view.current;
    if (editor) {
      closeCompletion(editor);
      editor.dispatch({
        effects: readOnly.current.reconfigure([
          EditorState.readOnly.of(props.disabled),
          EditorView.editable.of(!props.disabled),
        ]),
      });
    }
  }, [props.disabled]);
  return (
    <div className="cypher-editor">
      <div ref={host} className="cypher-code" />
      <div className="cypher-editor-help">
        <span>{notice}</span>
        <div className="actions">
          <button
            type="button"
            disabled={props.disabled}
            onMouseDown={(event) => event.preventDefault()}
            onClick={() => {
              const editor = view.current;
              if (editor) {
                editor.focus();
                startCompletion(editor);
              }
            }}
          >
            补全
          </button>
          <button
            type="button"
            disabled={loading}
            onClick={() => setRefresh((value) => value + 1)}
          >
            刷新补全
          </button>
          <span>Ctrl+Space 补全 · Ctrl/⌘+Enter 执行</span>
        </div>
      </div>
    </div>
  );
}
