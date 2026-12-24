import { useEffect, useId, useState, type ReactNode } from 'react';
import { Loader2, X } from 'lucide-react';
import type { CursorPage } from './types';

export type Notify = (message: string, tone?: 'success' | 'error' | 'info') => void;
/** version이 바뀌면 목록을 다시 읽는다. */
export type PanelProps = { version: number; notify: Notify };

export const localTime = (value: string) => new Date(value).toLocaleString('ko-KR', { dateStyle: 'medium', timeStyle: 'short' });

/**
 * 커서로 이어 읽는 목록.
 *
 * @param query 조회 조건. 바뀌면 앞의 목록을 지우고 처음부터 읽는다
 * @param refresh 바뀌면 지금 목록을 보여준 채로 처음부터 다시 읽는다
 */
export function usePages<T>(query: string, refresh: unknown, read: (cursor?: string) => Promise<CursorPage<T>>, notify: Notify) {
  const [loaded, setLoaded] = useState<{ query: string; page: CursorPage<T> }>();
  const [failed, setFailed] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  const page = loaded?.query === query ? loaded.page : undefined;

  useEffect(() => {
    let stale = false;
    setFailed(false);
    read()
      .then(next => { if (!stale) setLoaded({ query, page: next }); })
      .catch(error => { if (!stale) { setFailed(true); notify((error as Error).message, 'error'); } });
    return () => { stale = true; };
  }, [query, refresh, notify]);

  async function loadMore() {
    if (!page?.nextCursor) return;
    setLoadingMore(true);
    try {
      const next = await read(page.nextCursor);
      // 읽는 사이에 조건을 바꾸거나 새로 읽었으면 이어 붙이지 않는다.
      setLoaded(current => current === loaded ? { query, page: { ...next, items: [...page.items, ...next.items] } } : current);
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setLoadingMore(false); }
  }

  return { page, failed, loadingMore, loadMore };
}

/** 불러오는 중, 실패, 빈 목록, 이어 읽기를 모든 목록에서 같게 보여준다. */
export function PagedList<T>({ name, pages: { page, failed, loadingMore, loadMore }, empty, children }: {
  name: string;
  pages: ReturnType<typeof usePages<T>>;
  empty: ReactNode;
  children: (item: T) => ReactNode;
}) {
  if (!page) return failed
    ? <div className="admin-empty"><strong>{name} 불러오지 못했습니다</strong></div>
    : <div className="content-state"><Loader2 className="spin" />{name} 불러오는 중입니다</div>;
  if (page.items.length === 0) return <div className="admin-empty">{empty}</div>;
  return <>
    <div className="admin-item-list booking-list">{page.items.map(children)}</div>
    {page.nextCursor && <div className="booking-more"><button className="secondary-button" disabled={loadingMore} onClick={() => void loadMore()}>더 보기</button></div>}
  </>;
}

/** @param close 없으면 버튼으로만 닫을 수 있다 */
export function Dialog({ title, about, busy = false, close, submit, children }: {
  title: string;
  about?: string;
  busy?: boolean;
  close?: () => void;
  submit: () => void;
  children: ReactNode;
}) {
  const titleId = useId();
  return <div className="modal-backdrop" role="presentation" onMouseDown={event => { if (event.target === event.currentTarget && !busy) close?.(); }}>
    <section className="modal admin-action-modal" role="dialog" aria-modal="true" aria-labelledby={titleId}>
      <form onSubmit={event => { event.preventDefault(); submit(); }}>
        <header>
          <div>{about && <span>{about}</span>}<h2 id={titleId}>{title}</h2></div>
          {close && <button type="button" className="icon-button" disabled={busy} onClick={close} title="닫기"><X /></button>}
        </header>
        {children}
      </form>
    </section>
  </div>;
}
