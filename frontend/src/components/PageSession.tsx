import { useEffect, useState } from "react";
import type { ReactNode } from "react";

/** 首次访问才挂载；打开后只隐藏，避免切页销毁未保存编辑及恢复标识。
 * 图切换时由父级graph键统一销毁旧会话，不保留另一个图的服务端执行上下文。
 */
export function PageSession({
  active,
  children,
}: {
  active: boolean;
  children: ReactNode;
}) {
  const [opened, setOpened] = useState(active);
  useEffect(() => {
    if (active) setOpened(true);
  }, [active]);
  return <div hidden={!active}>{(active || opened) && children}</div>;
}
