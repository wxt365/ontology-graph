import { useEffect, useId, useLayoutEffect, useRef, useState } from "react";
import type { KeyboardEvent } from "react";
import { Check, ChevronDown } from "lucide-react";

/** 图列表在页面内定位，避免内嵌浏览器原生select弹窗与页面坐标错位。 */
export function GraphPicker({
  value,
  names,
  onChange,
}: {
  value: string;
  names: string[];
  onChange: (name: string) => boolean;
}) {
  const id = useId();
  const root = useRef<HTMLDivElement>(null),
    trigger = useRef<HTMLButtonElement>(null);
  const list = useRef<HTMLDivElement>(null);
  const [open, setOpen] = useState(false),
    [active, setActive] = useState(0);
  const [placement, setPlacement] = useState({ above: false, height: 240 });
  const search = useRef({ text: "", at: 0 });
  const options = [
    "",
    ...Array.from(new Set([...names, ...(value ? [value] : [])])),
  ];
  const current = options.indexOf(value);
  function show(index = current) {
    setActive(Math.max(0, index));
    setOpen(true);
  }
  function select(index: number) {
    // choose负责未保存编辑的确认；用户取消时不改变已选值。
    onChange(options[index]);
    setOpen(false);
    trigger.current?.focus();
  }
  useEffect(() => {
    if (!open) return;
    const close = (event: PointerEvent) => {
      if (!root.current?.contains(event.target as Node)) setOpen(false);
    };
    document.addEventListener("pointerdown", close);
    return () => document.removeEventListener("pointerdown", close);
  }, [open]);
  useLayoutEffect(() => {
    if (!open) return;
    const position = () => {
      const rect = trigger.current?.getBoundingClientRect();
      if (!rect) return;
      const below = window.innerHeight - rect.bottom - 12,
        above = rect.top - 12;
      const upwards =
        below < Math.min(options.length * 36 + 8, 240) && above > below;
      setPlacement({
        above: upwards,
        height: Math.max(36, Math.min(280, upwards ? above : below)),
      });
    };
    position();
    window.addEventListener("resize", position);
    window.addEventListener("scroll", position, true);
    return () => {
      window.removeEventListener("resize", position);
      window.removeEventListener("scroll", position, true);
    };
  }, [open, options.length]);
  useLayoutEffect(() => {
    if (!open || !list.current) return;
    const item = list.current.children[active] as HTMLElement | undefined;
    if (!item) return;
    const parent = list.current;
    if (item.offsetTop < parent.scrollTop) parent.scrollTop = item.offsetTop;
    else if (
      item.offsetTop + item.offsetHeight >
      parent.scrollTop + parent.clientHeight
    )
      parent.scrollTop =
        item.offsetTop + item.offsetHeight - parent.clientHeight;
  }, [open, active]);
  useEffect(() => {
    setActive((index) => Math.min(index, options.length - 1));
  }, [options.length]);
  function keydown(event: KeyboardEvent<HTMLButtonElement>) {
    const key = event.key;
    if (key === "Escape") {
      if (open) {
        event.preventDefault();
        setOpen(false);
      }
      return;
    }
    if (key === "Tab") {
      setOpen(false);
      return;
    }
    if (key === "Enter" || key === " ") {
      event.preventDefault();
      if (open) select(active);
      else show();
      return;
    }
    if (["ArrowDown", "ArrowUp", "Home", "End"].includes(key)) {
      event.preventDefault();
      if (!open)
        show(key === "Home" ? 0 : key === "End" ? options.length - 1 : current);
      else
        setActive((index) =>
          key === "Home"
            ? 0
            : key === "End"
              ? options.length - 1
              : Math.max(
                  0,
                  Math.min(
                    options.length - 1,
                    index + (key === "ArrowDown" ? 1 : -1),
                  ),
                ),
        );
      return;
    }
    if (key.length === 1 && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault();
      const now = Date.now();
      const text =
        (now - search.current.at < 700 ? search.current.text : "") +
        key.toLowerCase();
      search.current = { text, at: now };
      const found = options.findIndex((name) =>
        (name || "选择图").toLowerCase().startsWith(text),
      );
      if (found >= 0) {
        setActive(found);
        setOpen(true);
      }
    }
  }
  return (
    <div
      className="graph-picker"
      ref={root}
      onBlur={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget as Node | null))
          setOpen(false);
      }}
    >
      <button
        ref={trigger}
        type="button"
        role="combobox"
        aria-label="当前图"
        aria-expanded={open}
        aria-controls={id}
        aria-haspopup="listbox"
        aria-activedescendant={open ? `${id}-${active}` : undefined}
        className="graph-picker-trigger"
        onClick={() => (open ? setOpen(false) : show())}
        onKeyDown={keydown}
      >
        <span>{value || "选择图"}</span>
        <ChevronDown aria-hidden="true" />
      </button>
      {open && (
        <div
          ref={list}
          id={id}
          role="listbox"
          aria-label="可用图"
          className={`graph-picker-list${placement.above ? " above" : ""}`}
          style={{ maxHeight: placement.height }}
        >
          {options.map((name, index) => (
            <div
              key={name}
              id={`${id}-${index}`}
              role="option"
              aria-selected={name === value}
              className={index === active ? "highlighted" : ""}
              onPointerMove={() => setActive(index)}
              onMouseDown={(event) => event.preventDefault()}
              onClick={() => select(index)}
            >
              <span>{name || "选择图"}</span>
              {name === value && <Check aria-hidden="true" />}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
