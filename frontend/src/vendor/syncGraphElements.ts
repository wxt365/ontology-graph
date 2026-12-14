// 基于 Ontology-Playground syncGraphElements.ts 适配，MIT；版权与原许可见 frontend/public/Ontology-Playground-MIT.txt。
import type { Core, ElementDefinition } from "cytoscape";
/** 增量同步保持已有节点位置；删除节点后重新取得边集合，兼顾级联删除。 */
export function syncGraphElements(cy: Core, elements: ElementDefinition[]) {
  const desired = new Map(
    elements.map((element) => [String(element.data.id), element]),
  );
  const extent = cy.extent();
  let addedNodes = 0;
  const columns = Math.max(
    1,
    Math.ceil(
      Math.sqrt(
        elements.filter(
          (element) =>
            element.data.source == null &&
            !element.position &&
            !cy.getElementById(String(element.data.id)).length,
        ).length,
      ),
    ),
  );
  cy.batch(() => {
    cy.elements()
      .filter((element) => !desired.has(element.id()))
      .remove();
    for (const definition of elements) {
      const id = String(definition.data.id);
      let element = cy.getElementById(id);
      if (!element.length) {
        // 新增实例节点没有模型坐标，在当前视口附近错开放置，避免堆在原点。
        // 已有节点与显式坐标仍沿用原值，由画布决定是否整体重新布局。
        let position =
          definition.position ??
          (definition.data.source == null
            ? {
                x: (extent.x1 + extent.x2) / 2 + (addedNodes % columns) * 80,
                y:
                  (extent.y1 + extent.y2) / 2 +
                  Math.floor(addedNodes / columns) * 80,
              }
            : undefined);
        // 单点图的视口中心就是根节点；新增邻居不能再放到同一位置。
        if (
          position &&
          definition.data.source == null &&
          !definition.position
        ) {
          while (
            cy
              .nodes()
              .toArray()
              .some(
                (node) =>
                  Math.hypot(
                    node.position("x") - position!.x,
                    node.position("y") - position!.y,
                  ) < 56,
              )
          ) {
            addedNodes++;
            position = {
              x: (extent.x1 + extent.x2) / 2 + (addedNodes % columns) * 80,
              y:
                (extent.y1 + extent.y2) / 2 +
                Math.floor(addedNodes / columns) * 80,
            };
          }
        }
        cy.add({ ...definition, ...(position ? { position } : {}) });
        if (definition.data.source == null && !definition.position)
          addedNodes++;
        continue;
      }
      if (
        element.isEdge() &&
        (element.data("source") !== definition.data.source ||
          element.data("target") !== definition.data.target)
      )
        element = cy.collection(
          element.move({
            source: definition.data.source,
            target: definition.data.target,
          }),
        );
      element.data(definition.data);
      if (definition.position && element.isNode())
        element.position(definition.position);
    }
  });
}
