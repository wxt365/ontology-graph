import { useEffect, useId, useRef } from "react";
import type { ReactNode } from "react";
import { X } from "lucide-react";

/** 工具按需打开，内容保持挂载；原生dialog负责焦点约束及关闭后的焦点恢复。 */
export function WorkspaceDrawer({
  open,
  title,
  onClose,
  children,
}: {
  open: boolean;
  title: string;
  onClose: () => void;
  children: ReactNode;
}) {
  const dialog = useRef<HTMLDialogElement>(null),
    heading = useId();
  useEffect(() => {
    const value = dialog.current;
    if (open && !value?.open) value?.showModal();
    else if (!open && value?.open) value.close();
  }, [open]);
  return (
    <dialog
      ref={dialog}
      className="workspace-drawer"
      aria-labelledby={heading}
      onCancel={(event) => {
        event.preventDefault();
        onClose();
      }}
      onClose={() => {
        if (open) onClose();
      }}
    >
      <header className="drawer-header">
        <h2 id={heading}>{title}</h2>
        <button type="button" aria-label={`关闭${title}`} onClick={onClose}>
          <X aria-hidden="true" />
        </button>
      </header>
      <div className="drawer-body">{children}</div>
    </dialog>
  );
}
