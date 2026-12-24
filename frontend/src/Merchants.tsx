import { useEffect, useState } from 'react';
import { Building2, Loader2, Plus } from 'lucide-react';
import { api } from './api';
import { Dialog, localTime, type Notify, type PanelProps } from './bookingAdminParts';
import type { Merchant } from './types';

type Editing = { action: 'REGISTER' } | { action: 'RENAME' | 'SUSPEND'; merchant: Merchant };

/** 이 서버에서 예약을 받을 다른 사업자. 그 사업자의 예약과 고객은 담당자만 본다. */
export function Merchants({ version, notify }: PanelProps) {
  const [merchants, setMerchants] = useState<Merchant[]>();
  const [failed, setFailed] = useState(false);
  const [changes, setChanges] = useState(0);
  const [editing, setEditing] = useState<Editing>();
  const [resuming, setResuming] = useState<string>();

  useEffect(() => {
    let stale = false;
    setFailed(false);
    api.merchants()
      .then(next => { if (!stale) setMerchants(next); })
      .catch(error => { if (!stale) { setFailed(true); notify((error as Error).message, 'error'); } });
    return () => { stale = true; };
  }, [version, changes, notify]);

  const changed = () => setChanges(value => value + 1);

  async function resume(merchant: Merchant) {
    setResuming(merchant.tenantId);
    try {
      await api.resumeMerchant(merchant.tenantId);
      notify(`${merchant.name}의 이용을 다시 열었습니다.`, 'success');
      changed();
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setResuming(undefined); }
  }

  return <>
    <header className="seller-section-header booking-key-header">
      <div><h2>사업자</h2><span>이 서버에서 예약을 따로 받는 사업자입니다. 마켓의 예약은 등록하지 않아도 됩니다.</span></div>
      <button className="secondary-button" onClick={() => setEditing({ action: 'REGISTER' })}><Plus />사업자 등록</button>
    </header>
    {!merchants ? (failed
      ? <div className="admin-empty"><strong>사업자를 불러오지 못했습니다</strong></div>
      : <div className="content-state"><Loader2 className="spin" />사업자를 불러오는 중입니다</div>)
      : merchants.length === 0 ? <div className="admin-empty"><Building2 /><strong>등록한 사업자가 없습니다</strong></div>
        : <div className="admin-item-list booking-list">{merchants.map(merchant => {
          const active = merchant.status === 'ACTIVE';
          return <article key={merchant.tenantId} className={active ? undefined : 'booking-list__inactive'}>
            <header>
              <div><strong>{merchant.name}</strong><small>고객사 번호 {merchant.tenantId}</small></div>
              <div><strong>{active ? '이용 중' : '중지됨'}</strong></div>
            </header>
            <dl>
              <div><dt>등록</dt><dd>{localTime(merchant.createdAt)}</dd></div>
              <div><dt>결제</dt><dd>무료 예약만</dd></div>
            </dl>
            <footer>
              <button className="admin-action" onClick={() => setEditing({ action: 'RENAME', merchant })}>이름 바꾸기</button>
              {active
                ? <button className="admin-action admin-action--danger" onClick={() => setEditing({ action: 'SUSPEND', merchant })}>이용 중지</button>
                : <button className="admin-action admin-action--success" disabled={resuming === merchant.tenantId}
                  onClick={() => void resume(merchant)}>다시 열기</button>}
            </footer>
          </article>;
        })}</div>}
    {editing && (editing.action === 'SUSPEND'
      ? <SuspendDialog merchant={editing.merchant} notify={notify} onSaved={changed} close={() => setEditing(undefined)} />
      : <MerchantDialog merchant={editing.action === 'RENAME' ? editing.merchant : undefined} notify={notify} onSaved={changed}
        close={() => setEditing(undefined)} />)}
  </>;
}

type DialogProps = { notify: Notify; onSaved: () => void; close: () => void };

/** @param merchant 없으면 새로 등록한다 */
function MerchantDialog({ merchant, notify, onSaved, close }: DialogProps & { merchant?: Merchant }) {
  const [name, setName] = useState(merchant?.name ?? '');
  const [tenantId, setTenantId] = useState('');
  const { busy, save } = useSave({ notify, onSaved, close });

  return <Dialog title={merchant ? '이름 바꾸기' : '사업자 등록'} about={merchant && `고객사 번호 ${merchant.tenantId}`} busy={busy} close={close}
    submit={() => void save(
      () => merchant ? api.renameMerchant(merchant.tenantId, name.trim()) : api.registerMerchant(tenantId, name.trim()),
      merchant ? '이름을 바꿨습니다.' : '사업자를 등록했습니다. 담당자 계정을 연결해 주세요.')}>
    <label>이름<input autoFocus required maxLength={100} placeholder="예: 흙공방" value={name} onChange={event => setName(event.target.value)} />
      <small>고객이 여는 예약 확정 화면에도 나옵니다.</small></label>
    {!merchant && <>
      <label>고객사 번호<input required maxLength={64} pattern="[A-Za-z0-9][A-Za-z0-9_.:\-]*" autoCapitalize="none" spellCheck={false}
        placeholder="예: clay-studio" title="영문자나 숫자로 시작하고 영문자, 숫자, . _ : - 만 쓸 수 있습니다."
        value={tenantId} onChange={event => setTenantId(event.target.value)} />
        <small>영문자, 숫자, . _ : - 만 쓸 수 있고 나중에 바꿀 수 없습니다.</small></label>
      <p>등록한 뒤 로그인 서비스에서 담당자 계정의 <strong>tenant_id</strong>에 이 번호를, <strong>roles</strong>에 <strong>BOOKING_MANAGER</strong>를 넣어 주세요.
        담당자가 로그인하면 예약 관리만 보이고, API 키는 담당자가 직접 발급합니다.</p>
      <p>결제 계정을 아직 연결할 수 없어 무료 예약만 받을 수 있습니다.</p>
    </>}
    <footer>
      <button type="button" className="secondary-button" disabled={busy} onClick={close}>취소</button>
      <button type="submit" className="admin-action admin-action--success" disabled={busy || !name.trim() || (!merchant && !tenantId)}>
        {busy && <Loader2 className="spin" />}{merchant ? '저장' : '등록'}</button>
    </footer>
  </Dialog>;
}

function SuspendDialog({ merchant, notify, onSaved, close }: DialogProps & { merchant: Merchant }) {
  const { busy, save } = useSave({ notify, onSaved, close });

  return <Dialog title="이용 중지" about={merchant.name} busy={busy} close={close}
    submit={() => void save(() => api.suspendMerchant(merchant.tenantId), `${merchant.name}의 이용을 중지했습니다.`)}>
    <p>이 사업자의 API 키와 담당자 로그인이 바로 막힙니다. 이미 받은 예약과 키는 지우지 않으므로 다시 열면 그대로 쓸 수 있습니다.</p>
    <footer>
      <button type="button" className="secondary-button" disabled={busy} onClick={close}>닫기</button>
      <button type="submit" className="admin-action admin-action--danger" disabled={busy}>{busy && <Loader2 className="spin" />}중지 확정</button>
    </footer>
  </Dialog>;
}

function useSave({ notify, onSaved, close }: DialogProps) {
  const [busy, setBusy] = useState(false);

  async function save(request: () => Promise<unknown>, message: string) {
    setBusy(true);
    try {
      await request();
      notify(message, 'success');
      onSaved();
      close();
    } catch (error) {
      notify((error as Error).message, 'error');
      setBusy(false);
    }
  }

  return { busy, save };
}
