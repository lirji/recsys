import { Button } from 'antd';

export default function CursorButtons({
  label,
  stack,
  next,
  onChange,
}: {
  label: string;
  stack: string[];
  next?: string | null;
  onChange: (next: string[]) => void;
}) {
  if (!stack.length && !next) return null;
  const loop = !!next && stack.includes(next);
  return (
    <div className="catalog-links" role="group" aria-label={label + '翻页'}>
      <Button disabled={!stack.length} onClick={() => onChange([])}>
        首批
      </Button>
      <Button disabled={!stack.length} onClick={() => onChange(stack.slice(0, -1))}>
        上一批
      </Button>
      <span aria-live="polite">第 {stack.length + 1} 批</span>
      <Button disabled={!next || loop} onClick={() => next && onChange([...stack, next])}>
        下一批
      </Button>
      {loop && <span role="alert">游标重复，请回首批重新查询</span>}
    </div>
  );
}
