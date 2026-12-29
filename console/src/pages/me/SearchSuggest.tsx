import { useEffect, useId, useRef, useState, type KeyboardEvent } from 'react';
import { Button, Input, type InputRef } from 'antd';
import { SearchOutlined, UndoOutlined } from '@ant-design/icons';
import type { DeliveryInput, Pilot } from '../../api/personal';
import { suggest, type Suggestion } from '../../api/personalSearch';
import { toApiError } from '../../api/errors';
import { personalImages, personalSuggestions } from '../../config/personal';
import ImageSearch from './ImageSearch';

type Props = {
  pilot: Pilot;
  busy: boolean;
  disabled: boolean;
  noResults: boolean;
  onSubmit: (input: DeliveryInput, caption: string) => void;
  onEdit: () => void;
  revoke: () => void;
};

export default function SearchSuggest({
  pilot,
  busy,
  disabled,
  noResults,
  onSubmit,
  onEdit,
  revoke,
}: Props) {
  const input = useRef<InputRef>(null);
  const composing = useRef(false);
  const imeEnd = useRef(-Infinity);
  const serial = useRef(0);
  const listId = useId();
  const [draft, setDraft] = useState('');
  const [original, setOriginal] = useState('');
  const [image, setImage] = useState<string>();
  const [picking, setPicking] = useState(false);
  const [focused, setFocused] = useState(false);
  const [ime, setIme] = useState(false);
  const [open, setOpen] = useState(false);
  const [index, setIndex] = useState(-1);
  const [rows, setRows] = useState<Suggestion[]>([]);
  const [message, setMessage] = useState('');
  const term = draft.trim();
  const safe =
    term.length <= 128 && (!term || (/[\p{L}\p{N}]/u.test(term) && !/[\p{Cc}\p{Cf}]/u.test(term)));
  const valid = safe && (!!term || !!image);
  const visible = open && focused && !ime && rows.length > 0;
  const enabled =
    personalSuggestions && !!term && safe && term.length <= 64 && !ime && !busy && !disabled;
  const clear = () => {
    serial.current++;
    setRows([]);
    setIndex(-1);
    setMessage('');
    setOpen(false);
  };
  const edit = (value: string) => {
    clear();
    setDraft(value);
    setOriginal('');
    setOpen(true);
    onEdit();
  };
  const select = (row: Suggestion) => {
    clear();
    if (row.text !== term) setOriginal(original || term);
    setDraft(row.text);
    onEdit();
    input.current?.focus();
  };
  const submit = () => {
    if (!valid || disabled || busy || picking || composing.current) return;
    clear();
    onSubmit(
      {
        scene: 'SEARCH',
        size: 10,
        ...(term ? { query: term } : {}),
        ...(image ? { imageRef: image } : {}),
      },
      [term ? '“' + term + '”' : '', image ? '图片' : ''].filter(Boolean).join(' + '),
    );
  };
  useEffect(() => {
    const request = ++serial.current;
    if (!enabled || (!(open && focused) && !noResults)) return;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      void suggest(pilot, term, controller.signal)
        .then((values) => {
          if (controller.signal.aborted || request !== serial.current) return;
          setRows(values);
          setIndex(-1);
        })
        .catch((error) => {
          if (controller.signal.aborted || request !== serial.current) return;
          const info = toApiError(error);
          if (info.status === 401) {
            revoke();
            return;
          }
          setMessage('暂时没有可用的联想，仍可直接搜索。');
        });
    }, 260);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [enabled, term, pilot, revoke, open, focused, noResults]);
  const keys = (event: KeyboardEvent<HTMLInputElement>) => {
    if (composing.current || event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (event.key === 'Escape') {
      event.preventDefault();
      clear();
    } else if (visible && (event.key === 'ArrowDown' || event.key === 'ArrowUp')) {
      event.preventDefault();
      const next =
        event.key === 'ArrowDown'
          ? (index + 1) % rows.length
          : index <= 0
            ? rows.length - 1
            : index - 1;
      setIndex(next);
      document.getElementById(listId + '-' + next)?.scrollIntoView({ block: 'nearest' });
    } else if (event.key === 'Enter') {
      event.preventDefault();
      if (performance.now() - imeEnd.current < 70) return;
      if (visible && index >= 0 && rows[index]) select(rows[index]);
      else submit();
    }
  };
  return (
    <section className="obs-panel me-search" aria-label="搜索条件">
      <div className="me-search-row">
        <div className="me-search-input">
          <Input
            ref={input}
            size="large"
            aria-label="搜索片名"
            role="combobox"
            aria-autocomplete="list"
            aria-controls={visible ? listId : undefined}
            aria-expanded={visible}
            aria-activedescendant={visible && index >= 0 ? listId + '-' + index : undefined}
            autoComplete="off"
            allowClear
            placeholder="输入片名、别名或拼音"
            value={draft}
            maxLength={128}
            prefix={<SearchOutlined aria-hidden />}
            onFocus={() => setFocused(true)}
            onBlur={() => {
              setFocused(false);
              setIndex(-1);
            }}
            onKeyDown={keys}
            onCompositionStart={() => {
              composing.current = true;
              setIme(true);
              clear();
            }}
            onCompositionEnd={(e) => {
              composing.current = false;
              imeEnd.current = performance.now();
              setIme(false);
              edit(e.currentTarget.value);
            }}
            onChange={(e) => edit(e.target.value)}
          />
          {visible && (
            <ul id={listId} className="me-suggestions" role="listbox" aria-label="搜索建议">
              {rows.map((row, i) => (
                <li
                  key={row.text}
                  role="option"
                  aria-selected={index === i}
                  id={listId + '-' + i}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => select(row)}
                >
                  <span>{row.text}</span>
                  <span className="me-caption">
                    {row.kind === 'correction' ? '纠错建议' : '填入'}
                  </span>
                </li>
              ))}
            </ul>
          )}
        </div>
        <Button
          aria-label="搜索"
          type="primary"
          size="large"
          loading={busy}
          disabled={!valid || disabled || ime || picking}
          onClick={submit}
        >
          搜索
        </Button>
      </div>
      {!!original && (
        <div className="obs-line">
          <Button
            type="link"
            icon={<UndoOutlined />}
            onClick={() => {
              edit(original);
              input.current?.focus();
            }}
          >
            恢复原词
          </Button>
          <span>{original}</span>
        </div>
      )}
      {personalImages && (
        <ImageSearch
          pilot={pilot}
          disabled={disabled || busy}
          onBusy={setPicking}
          onChange={(value) => {
            setImage(value);
            onEdit();
          }}
          revoke={revoke}
        />
      )}
      {!safe && (
        <span className="me-caption" role="alert">
          请使用包含文字或数字的片名，最多 128 个字符。
        </span>
      )}
      {message && (
        <span className="me-caption" role="status">
          {message}
        </span>
      )}
      {noResults && !visible && rows.length > 0 && (
        <div className="obs-line">
          <span>{rows[0].kind === 'correction' ? '你是不是想找' : '试试这些片名'}</span>
          {rows.map((row) => (
            <Button key={row.text} onClick={() => select(row)}>
              {row.text}
            </Button>
          ))}
        </div>
      )}
    </section>
  );
}
