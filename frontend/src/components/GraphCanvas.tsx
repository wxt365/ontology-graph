import { useEffect, useRef, useState } from "react";
import type { ReactNode } from "react";
import cytoscape from "cytoscape";
import type { Core, ElementDefinition } from "cytoscape";
import { Maximize, LayoutGrid } from "lucide-react";
import { syncGraphElements } from "../vendor/syncGraphElements";
import { pretty } from "../model/client";

type Props = {
  elements: ElementDefinition[];
  model?: boolean;
  disabled?: boolean;
  onPositions?: (positions: { id: string; x: number; y: number }[]) => void;
  onPosition?: (id: string, x: number, y: number) => void;
  renderDetails?: (value: unknown) => ReactNode;
  manageCanvas?: boolean;
  sourceSelection?: {
    active: boolean;
    ids: string[];
    onToggle: (elementId: string) => void;
  };
};
export function GraphCanvas({
  elements,
  model = false,
  onPosition,
  onPositions,
  disabled = false,
  renderDetails,
  manageCanvas = false,
  sourceSelection,
}: Props) {
  const container = useRef<HTMLDivElement>(null),
    instance = useRef<Core | null>(null);
  const callbacks = useRef({ onPosition, onPositions, sourceSelection });
  callbacks.current = { onPosition, onPositions, sourceSelection };
  const [selected, setSelected] = useState<unknown>(null);
  const [layoutName, setLayoutName] = useState<
      "circle" | "grid" | "breadthfirst"
    >("circle"),
    [pinned, setPinned] = useState(false);
  const layout = () => {
    const cy = instance.current;
    if (!cy) return;
    cy.layout({
      name: model ? "grid" : layoutName,
      padding: 40,
      animate: false,
    }).run();
    if (model)
      callbacks.current.onPositions?.(
        cy.nodes().map((node) => ({
          id: node.id(),
          x: Math.round(node.position("x")),
          y: Math.round(node.position("y")),
        })),
      );
  };
  useEffect(() => {
    instance.current?.autoungrabify(disabled);
  }, [disabled]);
  useEffect(() => {
    if (!container.current) return;
    const cy = cytoscape({
      container: container.current,
      elements: [],
      style: [
        {
          selector: "node",
          style: {
            label: "data(label)",
            "background-color": "data(color)",
            color: "#272c2f",
            "font-size": 11,
            "text-valign": "bottom",
            "text-margin-y": 8,
            width: 32,
            height: 32,
            "text-wrap": "ellipsis",
            "text-max-width": "160px",
          },
        },
        {
          selector: "edge",
          style: {
            label: "data(label)",
            "curve-style": "bezier",
            "target-arrow-shape": "triangle",
            "target-arrow-color": "#878e92",
            "line-color": "#b6bdc0",
            width: 1.5,
            "font-size": 10,
            color: "#5b646a",
            "text-background-color": "#ffffff",
            "text-background-opacity": 1,
            "text-background-padding": "3px",
          },
        },
        {
          selector: 'edge[relationKind = "inheritance"]',
          style: {
            "line-style": "dashed",
            "target-arrow-fill": "hollow",
            "line-color": "#526a9b",
          },
        },
        {
          selector: 'edge[relationKind = "identity"]',
          style: {
            "line-style": "dotted",
            "line-color": "#126e65",
            "target-arrow-color": "#126e65",
          },
        },
        {
          selector: ":selected",
          style: {
            "border-width": 3,
            "border-color": "#183c38",
            "line-color": "#126e65",
            "target-arrow-color": "#126e65",
          },
        },
        {
          selector: "node.impact-source",
          style: { "border-width": 5, "border-color": "#126e65" },
        },
      ],
    });
    instance.current = cy;
    cy.on("tap", "node,edge", (event) => {
      const selection = callbacks.current.sourceSelection;
      if (selection?.active) {
        const id = event.target.data("value")?.elementId;
        if (event.target.isNode() && typeof id === "string")
          selection.onToggle(id);
        return;
      }
      setSelected(event.target.data("value"));
      setPinned(event.target.isNode() && event.target.locked());
    });
    cy.on("dragfree", "node", (event) => {
      const p = event.target.position();
      callbacks.current.onPosition?.(
        event.target.id(),
        Math.round(p.x),
        Math.round(p.y),
      );
    });
    const observer = new ResizeObserver(() => cy.resize());
    observer.observe(container.current);
    return () => {
      observer.disconnect();
      cy.destroy();
      instance.current = null;
    };
  }, []);
  useEffect(() => {
    const cy = instance.current;
    if (!cy) return;
    // 完全替换结果时也要布局；局部增量则保留已拖动节点的位置和视口。
    const retainsNode = elements.some(
      (element) =>
        element.data.source == null &&
        cy.getElementById(String(element.data.id)).isNode(),
    );
    syncGraphElements(cy, elements);
    // 批次更新后按身份更新详情，不能保留旧属性对象；元素被移除时关闭详情并取消该元素在途请求。
    const identity = (selected as { elementId?: string } | null)?.elementId;
    const retained =
      manageCanvas && identity
        ? elements.find((element) => element.data.value?.elementId === identity)
        : undefined;
    setSelected(retained?.data.value ?? null);
    cy.elements().unselect();
    if (retained) {
      const node = cy.getElementById(String(retained.data.id));
      node.select();
      setPinned(node.isNode() && node.locked());
    }
    if (!retainsNode && cy.nodes().length) {
      cy.layout({
        name:
          model && elements.every((e) => e.data.source || e.position)
            ? "preset"
            : "circle",
        padding: 48,
        animate: false,
      }).run();
      cy.fit(undefined, 48);
    }
  }, [elements, model, manageCanvas]);
  // 起点高亮独立于单元素详情选择，批次更新后仍按完整身份恢复。
  useEffect(() => {
    const ids = new Set(sourceSelection?.ids ?? []);
    instance.current?.nodes().forEach((node) => {
      node.toggleClass("impact-source", ids.has(node.data("value")?.elementId));
    });
  }, [sourceSelection?.ids, elements]);
  return (
    <>
      {renderDetails && elements.length > 0 && (
        <label className="graph-element-picker">
          查看图元素
          <select
            aria-label="查看图元素"
            value={
              elements.find((element) => element.data.value === selected)?.data
                .id ?? ""
            }
            onChange={(event) => {
              const element = elements.find(
                (value) => value.data.id === event.target.value,
              );
              setSelected(element?.data.value ?? null);
              instance.current?.elements().unselect();
              if (element)
                instance.current
                  ?.getElementById(String(element.data.id))
                  .select();
              setPinned(
                !!element &&
                  !!instance.current
                    ?.getElementById(String(element.data.id))
                    .locked(),
              );
            }}
          >
            <option value="">选择节点或边</option>
            {elements.map((element) => (
              <option
                key={String(element.data.id)}
                value={String(element.data.id)}
              >
                {String(element.data.label)}
              </option>
            ))}
          </select>
        </label>
      )}
      <div className="canvas-panel">
        <div className="canvas-tools">
          <button
            onClick={() => instance.current?.fit(undefined, 40)}
            title="适配视口"
          >
            <Maximize />
            适配
          </button>
          <button disabled={disabled} onClick={layout}>
            <LayoutGrid />
            布局
          </button>
          {manageCanvas && (
            <select
              aria-label="实例图布局"
              value={layoutName}
              onChange={(event) =>
                setLayoutName(
                  event.target.value as "circle" | "grid" | "breadthfirst",
                )
              }
            >
              <option value="circle">环形</option>
              <option value="grid">网格</option>
              <option value="breadthfirst">层次</option>
            </select>
          )}
        </div>

        <div
          ref={container}
          className="graph-canvas"
          role="img"
          aria-label={model ? "模型关系图" : "查询实例图"}
        />
        {!elements.length && (
          <div className="canvas-empty">
            {model
              ? "添加顶点和关系后显示模型"
              : "结果未返回可绘制的点、边或路径"}
          </div>
        )}
        {selected != null && (
          <aside className="element-detail">
            <button onClick={() => setSelected(null)}>关闭详情</button>
            <pre>{pretty(selected)}</pre>
            {manageCanvas &&
              (selected as { type?: string }).type !== "edge" && (
                <button
                  onClick={() => {
                    const definition = elements.find(
                      (element) => element.data.value === selected,
                    );
                    const node =
                      definition &&
                      instance.current?.getElementById(
                        String(definition.data.id),
                      );
                    if (node?.isNode()) {
                      if (node.locked()) node.unlock();
                      else node.lock();
                      setPinned(node.locked());
                    }
                  }}
                >
                  {pinned ? "解除固定位置" : "固定节点位置"}
                </button>
              )}
            {renderDetails?.(selected)}
          </aside>
        )}
      </div>
    </>
  );
}
