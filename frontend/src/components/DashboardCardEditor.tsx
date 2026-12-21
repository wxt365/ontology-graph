import { ArrowUp, ArrowDown } from "lucide-react";
import type { Card, Dashboard } from "../model/types";

type Props = {
  board: Dashboard;
  index: number;
  disabled: boolean;
  change: (card: Card) => void;
  onOpen: (card: Card) => void;
  setBoard: (value: Dashboard) => void;
};

/** 卡片配置只修改所属看板，刷新和临时参数由页面统一管理。 */
export function DashboardCardEditor({
  board,
  index,
  disabled,
  change,
  onOpen,
  setBoard,
}: Props) {
  const card = board.cards[index];
  return (
    <fieldset disabled={disabled}>
      <label>
        标题
        <input
          aria-label="卡片标题"
          value={card.title}
          onChange={(e) => change({ ...card, title: e.target.value })}
        />
      </label>
      <label>
        查询
        <textarea
          className="code"
          aria-label="卡片查询"
          value={card.cypher ?? ""}
          disabled={!!card.queryId}
          onChange={(e) => change({ ...card, cypher: e.target.value })}
        />
      </label>
      {card.queryId && (
        <p className="subtle">
          绑定查询 {card.queryId} · revision {String(card.queryRevision)}
          ；修改正文请在查询页另存或生成新修订
        </p>
      )}
      <label>
        参数 JSON
        <textarea
          className="code"
          aria-label="卡片参数"
          value={card.parameters}
          onChange={(e) => change({ ...card, parameters: e.target.value })}
        />
      </label>
      <div className="inline">
        <label>
          展示
          <select
            aria-label="卡片展示"
            value={card.view}
            onChange={(e) =>
              change({
                ...card,
                view: e.target.value as Card["view"],
              })
            }
          >
            <option value="text">文本</option>
            <option value="table">表格</option>
            <option value="graph">实例图</option>
          </select>
        </label>
        <label>
          宽度
          <select
            aria-label="卡片宽度"
            value={card.span}
            onChange={(e) =>
              change({
                ...card,
                span: Number(e.target.value) as 6 | 12,
              })
            }
          >
            <option value={6}>半行</option>
            <option value={12}>整行</option>
          </select>
        </label>
        <label>
          高度
          <input
            type="number"
            min={160}
            max={800}
            step={4}
            value={card.height}
            onChange={(e) =>
              change({ ...card, height: Number(e.target.value) })
            }
          />
        </label>
      </div>
      <div className="actions">
        <button
          disabled={index === 0}
          onClick={() => {
            const cards = [...board.cards];
            [cards[index - 1], cards[index]] = [cards[index], cards[index - 1]];
            setBoard({ ...board, cards });
          }}
          aria-label="向上移动"
        >
          <ArrowUp />
        </button>
        <button
          disabled={index === board.cards.length - 1}
          onClick={() => {
            const cards = [...board.cards];
            [cards[index + 1], cards[index]] = [cards[index], cards[index + 1]];
            setBoard({ ...board, cards });
          }}
          aria-label="向下移动"
        >
          <ArrowDown />
        </button>
        <button onClick={() => onOpen(card)}>在查询页打开</button>
        <button
          className="danger"
          onClick={() => {
            if (window.confirm(`移除卡片 ${card.title}？`))
              setBoard({
                ...board,
                cards: board.cards.filter((c) => c.id !== card.id),
              });
          }}
        >
          移除
        </button>
      </div>
    </fieldset>
  );
}
