// ── SEND INVOICE MAIL (Accountant role) ───────────────────────────
// Emails finished invoices to customers from the accounts mailbox. Uses api(), id(), esc(),
// showToast(), showModal(), closeModal() and formatDate() from app.js.

const IM = {
  tab: 'queue',
  bound: false,
  mailbox: null,
  rows: [],
  contacts: [],
  filter: { from: null, to: null, status: 'unsent', q: '' },
  contactFilter: { q: '', missingOnly: false },
  preview: null,
  pollTimer: null,
  busy: false,
  dirtyContacts: new Set(),
};

window.addEventListener('beforeunload', e => {
  if (IM.dirtyContacts.size) { e.preventDefault(); e.returnValue = ''; }
});

async function loadInvoiceMailPage() {
  if (!IM.bound) {
    IM.bound = true;
    document.querySelectorAll('.im-tab').forEach(b => b.addEventListener('click', () => {
      if (IM.tab === 'contacts' && b.dataset.imtab !== 'contacts' && IM.dirtyContacts.size
          && !confirm(`${IM.dirtyContacts.size} customer(s) have unsaved address changes. Leave without saving?`)) return;
      if (b.dataset.imtab !== 'contacts') IM.dirtyContacts.clear();
      IM.tab = b.dataset.imtab;
      document.querySelectorAll('.im-tab').forEach(x => x.classList.toggle('active', x === b));
      renderImTab();
    }));
    const today = new Date();
    const from = new Date(today); from.setDate(from.getDate() - 30);
    IM.filter.to = imIso(today);
    IM.filter.from = imIso(from);
  }
  await loadImMailbox();
  renderImTab();
}

function imIso(d) {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}

function imDateTime(v) {
  if (!v) return '—';
  const d = new Date(v);
  if (isNaN(d)) return v;
  return `${formatDate(v)} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}

/** Chip for a sent mail's delivery state (see InvoiceMailService.delivery). */
function imDeliveryChip(d, detail) {
  const t = detail ? ` title="${esc(detail)}"` : '';
  switch (d) {
    case 'DELIVERED': return `<span class="im-chip im-chip-green"${t}>✓ Delivered</span>`;
    case 'NO_BOUNCE': return `<span class="im-chip im-chip-green" title="No bounce came back within a day, so it reached the customer's server">✓ Sent · no bounce</span>`;
    case 'PENDING':   return `<span class="im-chip im-chip-grey" title="Sent. The delivery report usually arrives within minutes">✓ Sent · awaiting report</span>`;
    case 'DELAYED':   return `<span class="im-chip im-chip-amber"${t}>⏳ Delayed</span>`;
    case 'BOUNCED':   return `<span class="im-chip im-chip-red"${t}>✗ Bounced</span>`;
    default:          return `<span class="im-chip im-chip-green">✓ Sent</span>`;
  }
}

const IM_RCPT = { DELIVERED: '✓ delivered', RELAYED: '✓ accepted (no receipt from their server)', DELAYED: '⏳ delayed',
                  BOUNCED: '✗ bounced', PENDING: '… awaiting report' };

/** Per-recipient delivery lines for the log and mail history. */
function imRecipients(list) {
  if (!list || !list.length) return '';
  return list.map(r => `<div class="im-sub" style="color:${r.status === 'BOUNCED' ? 'var(--red)' : r.status === 'DELAYED' ? 'var(--amber)' : ''}">
      ${esc(r.address)} — ${esc(IM_RCPT[r.status] || r.status)}${r.detail ? ': ' + esc(r.detail) : ''}</div>`).join('');
}

function renderImTab() {
  if (IM.tab === 'queue') return loadImQueue();
  if (IM.tab === 'contacts') return loadImContacts();
  if (IM.tab === 'template') return loadImTemplate();
  if (IM.tab === 'schedules') return loadImSchedules();
  if (IM.tab === 'log') return loadImLog();
}

// ── mailbox connection ────────────────────────────────────────────

async function loadImMailbox() {
  try {
    IM.mailbox = (await api('/api/invoice-mail/mailbox')).data;
  } catch (e) {
    IM.mailbox = null;
  }
  renderImMailbox();
}

function renderImMailbox() {
  const m = IM.mailbox;
  const box = id('imMailboxBox');
  if (!m) { box.innerHTML = ''; return; }
  let html;
  const setupBtn = m.configured
    ? ` <button class="btn btn-outline btn-xs" id="imSetupBtn" title="Outlook app registration settings">⚙</button>`
    : ` <button class="btn btn-primary btn-sm" id="imSetupBtn">⚙ Set up Outlook</button>`;
  if (!m.configured) {
    html = `<span class="im-pill im-pill-red">Outlook not set up</span>`;
  } else if (m.connected) {
    const warn = m.accountMatchesFrom ? '' : ` <span title="Signed in as a different mailbox than ${esc(m.from)}">⚠</span>`;
    html = `<span class="im-pill im-pill-green">✓ Sending as ${esc(m.account)}${warn}</span>`
      + (m.deliveryTracking ? ''
          : ` <button class="btn btn-primary btn-xs" id="imConnectBtn" title="Sign in once more so the tracker may read the Delivered / Undeliverable reports">🔗 Reconnect to turn on delivery reports</button>`)
      + (m.mode === 'SIGNED_IN_MAILBOX'
          ? ` <button class="btn btn-outline btn-xs" id="imDisconnectBtn">Disconnect</button>` : '');
  } else {
    html = `<span class="im-pill im-pill-amber">Mailbox not connected</span>
            <button class="btn btn-primary btn-sm" id="imConnectBtn">🔗 Connect mailbox</button>`;
  }
  box.innerHTML = html + setupBtn;
  id('imSetupBtn')?.addEventListener('click', openImSetup);
  id('imConnectBtn')?.addEventListener('click', connectImMailbox);
  id('imDisconnectBtn')?.addEventListener('click', async () => {
    if (!confirm('Disconnect the accounts mailbox? Mails cannot be sent until it is connected again.')) return;
    try { await api('/api/invoice-mail/mailbox', 'DELETE'); showToast('Mailbox disconnected', 'info'); }
    catch (e) { showToast(e.message, 'error'); }
    loadImMailbox();
  });
}

/** One-time Outlook setup: the steps for the Microsoft 365 admin, and where to paste the two IDs. */
function openImSetup() {
  const m = IM.mailbox || {};
  showModal('Set up Outlook sending', `
    <p style="margin-top:0">Mail goes out through Microsoft 365. Someone with admin rights on the
       <strong>ameyaengineers.com</strong> Microsoft 365 account does this once (about 5 minutes):</p>
    <ol class="im-steps">
      <li>Open <a href="https://entra.microsoft.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade" target="_blank" rel="noopener"><strong>entra.microsoft.com → App registrations</strong></a>
          and click <strong>New registration</strong>.</li>
      <li>Name: <code>Dispatch Tracker Mail</code> · Supported account types: <strong>this organization only</strong> ·
          leave Redirect URI empty · click <strong>Register</strong>.</li>
      <li>On the app's <strong>Overview</strong> page, copy the <strong>Application (client) ID</strong> and the
          <strong>Directory (tenant) ID</strong> into the boxes below.</li>
      <li><strong>API permissions → Add a permission → Microsoft Graph → Delegated permissions</strong>, tick
          <code>Mail.Send</code>, <code>User.Read</code> and <code>offline_access</code>, click <strong>Add permissions</strong>,
          then <strong>Grant admin consent for Ameya</strong>.</li>
      <li><strong>Authentication</strong> (left menu) → scroll to <strong>Advanced settings</strong> →
          <strong>Allow public client flows</strong> = <strong>Yes</strong> → <strong>Save</strong>.</li>
    </ol>
    <div class="im-form" style="margin-top:6px">
      <label for="imCfgClient">Client ID</label>
      <input class="filter-input im-wide" id="imCfgClient" value="${esc(m.clientId || '')}" placeholder="Application (client) ID">
      <label for="imCfgTenant">Tenant ID</label>
      <input class="filter-input im-wide" id="imCfgTenant" value="${esc(m.tenantId && m.tenantId !== 'organizations' ? m.tenantId : '')}" placeholder="Directory (tenant) ID">
    </div>
    <p class="im-sub">No password is stored here. After saving, click <strong>Connect mailbox</strong> and sign in as
      <strong>${esc(m.from || 'accounts@ameyaengineers.com')}</strong> once in Chrome. Nothing is sent to customers while test mode is on.</p>`,
    [{ label: 'Cancel', cls: 'btn-outline', close: true }, { label: 'Save', cls: 'btn-primary', id: 'imCfgSave' }],
    { wide: true });
  id('imCfgSave').onclick = async () => {
    try {
      IM.mailbox = (await api('/api/invoice-mail/mailbox/config', 'PUT', {
        clientId: id('imCfgClient').value, tenantId: id('imCfgTenant').value,
      })).data;
      closeModal();
      renderImMailbox();
      showToast('Saved — now click Connect mailbox', 'success');
    } catch (e) {
      showToast(e.message, 'error');
    }
  };
}

async function connectImMailbox() {
  let r;
  try {
    r = (await api('/api/invoice-mail/mailbox/connect', 'POST')).data;
  } catch (e) {
    showToast(e.message, 'error');
    return;
  }
  showModal('Connect the accounts mailbox', `
    <ol class="im-steps">
      <li>Open <a href="${esc(r.verificationUri)}" target="_blank" rel="noopener"><strong>${esc(r.verificationUri)}</strong></a>
          in the Chrome window where <strong>${esc(IM.mailbox?.from || 'accounts@')}</strong> is signed in to Outlook.</li>
      <li>Enter this code:
        <div class="im-code-row">
          <span class="im-code" id="imUserCode">${esc(r.userCode)}</span>
          <button class="btn btn-outline btn-xs" id="imCopyCode">Copy</button>
        </div></li>
      <li>Pick the <strong>${esc(IM.mailbox?.from || 'accounts')}</strong> account and accept.</li>
    </ol>
    <div id="imConnectState" class="alert alert-info" style="display:block">Waiting for you to sign in…</div>`,
    [{ label: 'Close', cls: 'btn-outline', close: true }]);
  id('imCopyCode').onclick = () => { navigator.clipboard?.writeText(r.userCode); showToast('Code copied', 'info'); };
  window.open(r.verificationUri, '_blank', 'noopener');

  clearInterval(IM.pollTimer);
  const stopAt = Date.now() + (r.expiresIn || 900) * 1000;
  IM.pollTimer = setInterval(async () => {
    const stateEl = id('imConnectState');
    if (!stateEl || id('modal').style.display === 'none' || Date.now() > stopAt) {
      clearInterval(IM.pollTimer);
      return;
    }
    try {
      const p = (await api('/api/invoice-mail/mailbox/connect/poll', 'POST')).data;
      if (p.state === 'PENDING') return;
      clearInterval(IM.pollTimer);
      if (p.state === 'CONNECTED') {
        stateEl.className = p.accountMatchesFrom ? 'alert alert-success' : 'alert alert-warn';
        stateEl.innerHTML = p.accountMatchesFrom
          ? `✓ Connected as <strong>${esc(p.account)}</strong>. You can close this window.`
          : `Connected as <strong>${esc(p.account)}</strong>, which is not ${esc(IM.mailbox?.from)}. Mails will go out from ${esc(p.account)}. Disconnect and sign in again with the accounts mailbox if that is wrong.`;
        loadImMailbox();
      } else {
        stateEl.className = 'alert alert-error';
        stateEl.textContent = p.state === 'EXPIRED' ? 'The code expired. Close this and click Connect mailbox again.'
          : (p.message || 'Sign-in failed');
      }
    } catch (e) {
      clearInterval(IM.pollTimer);
      stateEl.className = 'alert alert-error';
      stateEl.textContent = e.message;
    }
  }, Math.max(3, r.interval || 5) * 1000);
}

function imBanner(tpl) {
  const el = id('imBanner');
  if (!tpl) return;
  el.innerHTML = tpl.testMode
    ? `<div class="alert alert-warn" style="display:block;margin-bottom:12px">
         <strong>Test mode is on.</strong> Only <strong>@ameyaengineers.com</strong> addresses receive mail; customer
         addresses are held back. <strong>${esc(tpl.testTo)}</strong> (CC <strong>${esc(tpl.testCc)}</strong>) always gets a copy.
         Mails are marked [TEST] and not counted as sent.
       </div>`
    : '';
}

// ── queue ─────────────────────────────────────────────────────────

async function loadImQueue() {
  const c = id('imContent');
  c.innerHTML = `
    <div class="im-toolbar">
      <label>From <input type="date" class="filter-select" id="imFrom" value="${esc(IM.filter.from)}"></label>
      <label>To <input type="date" class="filter-select" id="imTo" value="${esc(IM.filter.to)}"></label>
      <select class="filter-select" id="imStatus">
        <option value="unsent">Not yet mailed</option>
        <option value="ready">Ready to send</option>
        <option value="attention">Needs attention</option>
        <option value="sent">Mailed</option>
        <option value="failed">Last attempt failed</option>
        <option value="bounced">Bounced / delayed</option>
        <option value="manual">Mailed by hand</option>
        <option value="all">All invoices</option>
      </select>
      <input type="search" class="filter-input" id="imSearch" placeholder="Search invoice, DL, customer…" value="${esc(IM.filter.q)}">
      <button class="btn btn-outline btn-sm" id="imScheduleBtn" style="margin-left:auto" title="Send at a chosen date and time">🕒 Schedule</button>
      <button class="btn btn-success btn-sm" id="imBulkBtn" disabled>✉ Send selected</button>
    </div>
    <div id="imQueueBody"><div class="empty-state">Loading invoices…</div></div>`;
  id('imStatus').value = IM.filter.status;
  id('imFrom').onchange = e => { IM.filter.from = e.target.value; fetchImQueue(); };
  id('imTo').onchange = e => { IM.filter.to = e.target.value; fetchImQueue(); };
  id('imStatus').onchange = e => { IM.filter.status = e.target.value; renderImQueue(); };
  id('imSearch').oninput = e => { IM.filter.q = e.target.value; renderImQueue(); };
  id('imBulkBtn').onclick = sendImBulk;
  id('imScheduleBtn').onclick = openImSchedule;

  try {
    imBanner((await api('/api/invoice-mail/template')).data);
  } catch (e) { /* banner is informational */ }
  await fetchImQueue();
}

async function fetchImQueue() {
  const body = id('imQueueBody');
  if (!body) return;
  body.innerHTML = `<div class="empty-state">Loading invoices…</div>`;
  try {
    const q = new URLSearchParams();
    if (IM.filter.from) q.set('from', IM.filter.from);
    if (IM.filter.to) q.set('to', IM.filter.to);
    IM.rows = (await api(`/api/invoice-mail/queue?${q}`)).data || [];
    renderImQueue();
  } catch (e) {
    body.innerHTML = `<div class="alert alert-error" style="display:block">${esc(e.message)}</div>`;
  }
}

function imMailed(r) { return r.sentCount > 0; }

function renderImQueue() {
  const body = id('imQueueBody');
  if (!body) return;
  const q = IM.filter.q.trim().toLowerCase();
  const rows = IM.rows.filter(r => {
    if (q && ![r.invoiceNumber, r.woNumber, r.customerName, r.invoiceFileName].some(v => (v || '').toLowerCase().includes(q))) return false;
    switch (IM.filter.status) {
      case 'unsent':    return !imMailed(r) && !r.manualSender;
      case 'ready':     return !imMailed(r) && !r.blocker;
      case 'attention': return !imMailed(r) && !!r.blocker && !r.manualSender;
      case 'manual':    return !!r.manualSender;
      case 'sent':      return imMailed(r);
      case 'failed':    return r.lastStatus === 'FAILED';
      case 'bounced':   return r.delivery === 'BOUNCED' || r.delivery === 'DELAYED';
      default:          return true;
    }
  });

  if (!rows.length) {
    body.innerHTML = `<div class="empty-state">No invoices match. ${IM.rows.length} invoice(s) in this date range.</div>`;
    updateImBulk();
    return;
  }

  const money = v => v == null ? '' : Number(v).toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  const bounced = IM.rows.filter(r => r.delivery === 'BOUNCED').length;
  body.innerHTML = `
    ${bounced && IM.filter.status !== 'bounced' ? `<div class="alert alert-error" style="display:block;margin-bottom:10px">
      ✗ <strong>${bounced}</strong> invoice mail(s) bounced. <a href="#" id="imShowBounced">Show them</a> — correct the address on
      Customer contacts, then send again.</div>` : ''}
    <div class="im-count">${rows.length} of ${IM.rows.length} invoice(s)</div>
    <div class="im-table-wrap">
    <table class="im-table">
      <thead><tr>
        <th><input type="checkbox" id="imPickAll" title="Select all ready"></th>
        <th>Invoice</th><th>Date</th><th>Customer</th><th>Send to</th><th>Attachment</th><th>Status</th><th></th>
      </tr></thead>
      <tbody>${rows.map(r => {
        const attach = !r.invoiceFileId ? `<span class="im-bad">No PDF</span>`
          : r.sendSplit
            ? (r.splitCount ? `<span class="im-chip im-chip-purple">${r.splitCount} split invoices${r.mailPerSplit ? ' · 1 mail each' : ''}</span>`
                            : `<span class="im-bad">Splits not generated</span>`)
            : r.onePo ? `<span class="im-chip" title="Only one PO on this invoice, so it is sent as it is">Invoice PDF · 1 PO</span>`
            : `<span class="im-chip">Invoice PDF</span>`;
        let status;
        if (r.sentCount > 0) status = imDeliveryChip(r.delivery, r.deliveryDetail)
          + (r.sentCount > 1 ? ` <span class="im-sub">×${r.sentCount}</span>` : '')
          + (r.delivery === 'BOUNCED' && r.deliveryDetail ? `<div class="im-sub" style="color:var(--red)">${esc(r.deliveryDetail)}</div>` : '');
        else if (r.lastStatus === 'FAILED') status = `<span class="im-chip im-chip-red">Failed</span>`;
        else if (r.lastStatus === 'SENT' && r.lastTestMode) status = `<span class="im-chip im-chip-amber">Test sent</span>`;
        else if (r.manualSender) status = `<span class="im-chip im-chip-purple" title="Accounts mails this customer's invoices by hand">Manual</span>`;
        else status = `<span class="im-chip im-chip-grey">Not sent</span>`;
        const when = r.lastSentAt ? `<div class="im-sub">${esc(imDateTime(r.lastSentAt))} · ${esc(r.lastSentBy || '')}</div>` : '';
        const to = r.manualSender
          ? `<div><strong>Sent manually by ${esc(r.manualSender)}</strong></div><div class="im-sub">Accounts mails this customer by hand</div>`
          : r.contactMissing
          ? `<a href="#" class="im-bad im-edit-contact" data-customer="${esc(r.customerName)}">+ add email</a>`
          : `<div class="im-addr" title="${esc(r.to)}">${esc(r.to)}</div>${r.cc ? `<div class="im-sub im-addr" title="${esc(r.cc)}">cc ${esc(r.cc)}</div>` : ''}`;
        return `<tr class="${r.blocker && !r.manualSender ? 'im-row-blocked' : ''}">
          <td><input type="checkbox" class="im-pick" value="${r.workOrderId}" ${r.blocker ? 'disabled title="' + esc(r.blocker) + '"' : ''}></td>
          <td><strong>${esc(r.invoiceNumber || '—')}</strong><div class="im-sub">${esc(r.woNumber)}</div></td>
          <td style="white-space:nowrap">${esc(formatDate(r.invoiceDate))}</td>
          <td>${esc(r.customerName)}<div class="im-sub">${esc(r.invoiceType || '')}${r.currency ? ' · ' + esc(r.currency) + ' ' + money(r.invoiceValue) : ''}</div></td>
          <td>${to}</td>
          <td>${attach}</td>
          <td>${status}${when}</td>
          <td>${r.manualSender ? '' : `<button class="btn btn-primary btn-xs im-open" data-id="${r.workOrderId}">Preview &amp; send</button>`}</td>
        </tr>`;
      }).join('')}</tbody>
    </table></div>`;

  body.querySelectorAll('.im-open').forEach(b => b.onclick = () => openImPreview(Number(b.dataset.id)));
  id('imShowBounced')?.addEventListener('click', e => {
    e.preventDefault();
    IM.filter.status = 'bounced';
    id('imStatus').value = 'bounced';
    renderImQueue();
  });
  body.querySelectorAll('.im-pick').forEach(b => b.onchange = updateImBulk);
  body.querySelectorAll('.im-edit-contact').forEach(a => a.onclick = e => {
    e.preventDefault();
    editImContact(a.dataset.customer, () => fetchImQueue());
  });
  id('imPickAll').onchange = e => {
    body.querySelectorAll('.im-pick:not(:disabled)').forEach(c => c.checked = e.target.checked);
    updateImBulk();
  };
  updateImBulk();
}

function updateImBulk() {
  const n = document.querySelectorAll('.im-pick:checked').length;
  const b = id('imBulkBtn');
  if (!b) return;
  b.disabled = n === 0 || IM.busy;
  b.textContent = n ? `✉ Send selected (${n})` : '✉ Send selected';
}

async function sendImBulk() {
  const ids = [...document.querySelectorAll('.im-pick:checked')].map(c => Number(c.value));
  if (!ids.length || IM.busy) return;
  if (!confirm(`Send the standard invoice mail for ${ids.length} invoice(s)?`)) return;
  IM.busy = true;
  const b = id('imBulkBtn');
  b.disabled = true; b.textContent = 'Sending…';
  try {
    const results = (await api('/api/invoice-mail/send-bulk', 'POST', { workOrderIds: ids })).data || [];
    const ok = results.filter(r => r.ok).length;
    showModal('Send result', `
      <p style="margin-top:0"><strong>${ok}</strong> of ${results.length} invoice(s) mailed.</p>
      <table class="im-table"><tbody>${results.map(r => `
        <tr><td>${esc(r.woNumber)}</td>
            <td style="color:${r.ok ? 'var(--green)' : 'var(--red)'}">${r.ok ? '✓' : '✗'} ${esc(r.message || '')}</td></tr>`).join('')}
      </tbody></table>`, [{ label: 'Close', cls: 'btn-outline', close: true }]);
  } catch (e) {
    showToast(e.message, 'error');
  } finally {
    IM.busy = false;
    fetchImQueue();
  }
}

// ── preview & send ────────────────────────────────────────────────

async function openImPreview(woId) {
  let p;
  try {
    p = (await api(`/api/invoice-mail/${woId}/preview`)).data;
  } catch (e) {
    showToast(e.message, 'error');
    return;
  }
  IM.preview = p;
  const invoice = (p.available || []).find(a => a.kind === 'INVOICE');
  const selected = new Set((p.mails || []).flatMap(m => m.fileIds));
  const perSplit = p.mailPerSplit;
  const alreadyMailed = (p.history || []).some(h => h.status === 'SENT' && !h.testMode);

  const attRows = (p.available || []).map(a => `
    <label class="im-att">
      <input type="checkbox" class="im-att-pick" value="${a.fileId}" ${selected.has(a.fileId) ? 'checked' : ''} ${a.sizeKb < 0 ? 'disabled' : ''}>
      <span class="im-chip ${a.kind === 'SPLIT' ? 'im-chip-purple' : ''}">${a.kind === 'SPLIT' ? 'Split' : 'Invoice'}</span>
      <a href="${esc(a.downloadUrl)}" target="_blank" rel="noopener">${esc(a.name)}</a>
      <span class="im-sub">${a.poNumber ? 'PO ' + esc(a.poNumber) + ' · ' : ''}${a.sizeKb < 0 ? 'missing on server' : a.sizeKb + ' KB'}</span>
    </label>`).join('') || `<div class="im-bad">No invoice PDF is attached to this DL.</div>`;

  const splitBtn = p.sendSplit && invoice && !(p.available || []).some(a => a.kind === 'SPLIT')
    ? `<button class="btn btn-outline btn-xs" id="imGenSplit">✂ Generate split invoices now</button>` : '';

  const history = (p.history || []).length ? `
    <details class="im-history"><summary>Mail history (${p.history.length})</summary>
      <table class="im-table"><tbody>${p.history.map(h => `
        <tr><td style="white-space:nowrap">${esc(imDateTime(h.sentAt))}</td>
            <td>${h.status === 'SENT' ? (h.testMode ? '<span class="im-chip im-chip-amber">Test</span>' : imDeliveryChip(h.delivery, h.deliveryDetail)) : '<span class="im-chip im-chip-red">Failed</span>'}</td>
            <td>${esc(h.subject)}<div class="im-sub">to ${esc(h.to)}${h.cc ? ' · cc ' + esc(h.cc) : ''} · by ${esc(h.sentBy)}</div>
                ${h.error ? `<div class="im-sub" style="color:var(--red)">${esc(h.error)}</div>` : ''}
                ${h.delivery === 'BOUNCED' || h.delivery === 'DELAYED' ? imRecipients(h.recipients) : ''}</td></tr>`).join('')}
      </tbody></table></details>` : '';

  showModal(`Mail invoice ${p.invoiceNumber || ''} — ${p.customerName}`, `
    ${p.testMode ? `<div class="alert alert-warn" style="display:block;margin-bottom:10px">Test mode — only @ameyaengineers.com addresses below will receive this, plus <strong>${esc(p.testTo)}</strong> (cc ${esc(p.testCc)}). Customer addresses are held back.</div>` : ''}
    ${(p.warnings || []).map(w => `<div class="alert alert-warn" style="display:block;margin-bottom:8px">⚠ ${esc(w)}</div>`).join('')}
    <div class="im-form">
      <label>From</label><div class="im-sub" style="padding-top:6px">${esc(p.from)}</div>
      <label for="imToAddr">To</label>
      <div><input class="filter-input im-wide" id="imToAddr" value="${esc(p.to || '')}" placeholder="customer@example.com, other@example.com">
           <label class="im-inline"><input type="checkbox" id="imSaveContact"> Save as this customer's addresses</label></div>
      <label for="imCcAddr">CC</label>
      <input class="filter-input im-wide" id="imCcAddr" value="${esc(p.cc || '')}">
      <label>Attach</label>
      <div>${attRows} ${splitBtn}
        ${(p.available || []).some(a => a.kind === 'SPLIT')
          ? `<label class="im-inline"><input type="checkbox" id="imPerSplit" ${perSplit ? 'checked' : ''}> One mail per split invoice</label>` : ''}
      </div>
      <label>Subject</label>
      <div id="imSubjects"></div>
      <label>Message</label>
      <div class="im-body" id="imBody" contenteditable="true">${p.bodyHtml || ''}</div>
    </div>
    ${alreadyMailed ? `<label class="im-inline" style="margin-top:8px"><input type="checkbox" id="imResend"> This invoice was already mailed — send it again</label>` : ''}
    ${history}`,
    [
      { label: 'Cancel', cls: 'btn-outline', close: true },
      { label: '✉ Send', cls: 'btn-success', id: 'imSendBtn' },
    ], { wide: true });

  const originalBody = id('imBody').innerHTML;
  const rebuild = () => {
    const picks = [...document.querySelectorAll('.im-att-pick:checked')].map(c => Number(c.value));
    const per = id('imPerSplit')?.checked;
    const byId = Object.fromEntries((p.available || []).map(a => [a.fileId, a]));
    const base = n => (n || '').replace(/\.pdf$/i, '');
    let mails;
    if (per) mails = picks.map(fid => ({ subject: base(byId[fid].name), fileIds: [fid] }));
    else mails = picks.length ? [{ subject: base(invoice ? invoice.name : byId[picks[0]].name), fileIds: picks }] : [];
    IM.previewMails = mails;
    id('imSubjects').innerHTML = mails.length
      ? mails.map((m, i) => `<input class="filter-input im-wide im-subject" data-i="${i}" value="${esc(m.subject)}"
           title="${esc(m.fileIds.map(f => byId[f].name).join(', '))}">`).join('')
      : `<div class="im-bad">Choose at least one file to attach.</div>`;
    document.querySelectorAll('.im-subject').forEach(inp => inp.oninput = () => { IM.previewMails[inp.dataset.i].subject = inp.value; });
    id('imSendBtn').disabled = !mails.length;
    id('imSendBtn').textContent = mails.length > 1 ? `✉ Send ${mails.length} mails` : '✉ Send';
  };
  document.querySelectorAll('.im-att-pick').forEach(c => c.onchange = rebuild);
  if (id('imPerSplit')) id('imPerSplit').onchange = rebuild;
  rebuild();

  id('imGenSplit')?.addEventListener('click', async () => {
    const b = id('imGenSplit');
    b.disabled = true; b.textContent = 'Generating…';
    try {
      const res = await api(`/api/workorders/${woId}/invoice/split`, 'POST');
      showToast(res.message || 'Split invoices generated', 'success');
      openImPreview(woId);
    } catch (e) {
      showToast(e.message, 'error');
      b.disabled = false; b.textContent = '✂ Generate split invoices now';
    }
  });

  id('imSendBtn').onclick = async () => {
    const btn = id('imSendBtn');
    const body = id('imBody').innerHTML;
    const req = {
      to: id('imToAddr').value,
      cc: id('imCcAddr').value,
      bodyHtml: body !== originalBody ? body : null,
      mails: IM.previewMails,
      resend: !!id('imResend')?.checked,
    };
    if (alreadyMailed && !req.resend && !p.testMode) {
      showToast('This invoice was already mailed. Tick "send it again" to resend.', 'error');
      return;
    }
    btn.disabled = true; btn.textContent = 'Sending…';
    try {
      if (id('imSaveContact').checked) {
        const c = IM.contacts.find(x => x.customerName.toLowerCase() === p.customerName.toLowerCase()) || {};
        await api('/api/invoice-mail/contacts', 'PUT', {
          customerName: p.customerName, to: req.to, cc: req.cc,
          sendSplit: c.sendSplit ?? p.sendSplit, mailPerSplit: !!id('imPerSplit')?.checked, notes: c.notes || null,
          manualSender: c.manualSender || null,
        });
      }
      const res = await api(`/api/invoice-mail/${woId}/send`, 'POST', req);
      showToast(res.message || 'Mail sent', 'success');
      closeModal();
      fetchImQueue();
    } catch (e) {
      showToast(e.message, 'error');
      btn.disabled = false; btn.textContent = 'Retry send';
    }
  };
}

// ── customer contacts ─────────────────────────────────────────────

async function loadImContacts() {
  const c = id('imContent');
  c.innerHTML = `
    <div class="im-toolbar">
      <input type="search" class="filter-input" id="imCSearch" placeholder="Search customer…" value="${esc(IM.contactFilter.q)}">
      <label class="im-inline"><input type="checkbox" id="imCMissing" ${IM.contactFilter.missingOnly ? 'checked' : ''}> Only customers without an email</label>
      <span class="im-sub" id="imCCount" style="margin-left:auto"></span>
      <button class="btn btn-outline btn-xs" id="imCExport" title="Download every saved address as a spreadsheet (CSV)">⬇ Export</button>
    </div>
    <p class="im-sub" style="margin:0 0 10px">Addresses are kept per DL customer name. Separate several addresses with commas,
      or paste them straight from Outlook (names are dropped, addresses kept). Each address is checked before saving, and
      every change is kept in the customer's history.
      “Split” sends the PO-wise split invoices instead of the plain invoice. It applies to Sulzer companies only;
      each split goes in a mail of its own, named after the split (e.g. INV 26220-A …), and an invoice with a single PO goes as it is. Trillium UK gets one mail a month with all that month's invoices.</p>
    <div id="imContactBody"><div class="empty-state">Loading…</div></div>`;
  id('imCSearch').oninput = e => { IM.contactFilter.q = e.target.value; renderImContacts(); };
  id('imCMissing').onchange = e => { IM.contactFilter.missingOnly = e.target.checked; renderImContacts(); };
  id('imCExport').onclick = exportImContacts;
  try {
    IM.contacts = (await api('/api/invoice-mail/contacts')).data || [];
    renderImContacts();
  } catch (e) {
    id('imContactBody').innerHTML = `<div class="alert alert-error" style="display:block">${esc(e.message)}</div>`;
  }
}

function renderImContacts() {
  const body = id('imContactBody');
  if (!body) return;
  const q = IM.contactFilter.q.trim().toLowerCase();
  const list = IM.contacts.filter(c =>
    (!q || c.customerName.toLowerCase().includes(q) || (c.tallyName || '').toLowerCase().includes(q))
    && (!IM.contactFilter.missingOnly || (!c.to && !c.manualSender)));
  const withMail = IM.contacts.filter(c => c.to).length, manual = IM.contacts.filter(c => c.manualSender).length;
  if (id('imCCount')) id('imCCount').textContent = `${withMail} of ${IM.contacts.length} customers have an email`
    + (manual ? ` · ${manual} mailed by hand` : '');
  body.innerHTML = `
    <div class="im-table-wrap"><table class="im-table">
      <thead><tr><th>Customer (as on DL)</th><th>To</th><th>CC</th><th title="Send PO-wise split invoices">Split</th><th title="One mail per split invoice">1 mail / split</th><th title="Person in Accounts who mails this customer by hand. Leave empty to mail from the tracker.">Sent manually by</th><th>Notes</th><th></th></tr></thead>
      <tbody>${list.map((c, i) => `
        <tr data-name="${esc(c.customerName)}">
          <td><strong>${esc(c.customerName)}</strong>${c.tallyName && c.tallyName.toLowerCase() !== c.customerName.toLowerCase() ? `<div class="im-sub">Tally: ${esc(c.tallyName)}</div>` : ''}
              ${c.updatedBy ? `<div class="im-sub">saved ${esc(imDateTime(c.updatedAt))} by ${esc(c.updatedBy)} ·
                 <a href="#" class="im-c-hist">history</a></div>` : ''}
              ${(c.bounced || []).map(b => `<div class="im-sub" style="color:var(--red)">✗ ${esc(b)}</div>`).join('')}</td>
          ${c.manualSender ? `
          <td colspan="2"><div class="im-manual">✋ Mailed manually by <strong>${esc(c.manualSender)}</strong>
            <div class="im-sub">Accounts emails this party by hand. The tracker does not send or record mails for it.
              To mail from the tracker again, clear “Sent manually by” and save.</div></div></td>` : `
          <td><textarea class="filter-input im-ta im-c-to" rows="2">${esc(c.to || '')}</textarea></td>
          <td><textarea class="filter-input im-ta im-c-cc" rows="2">${esc(c.cc || '')}</textarea></td>`}
          <td style="text-align:center"><input type="checkbox" class="im-c-split" ${c.sendSplit ? 'checked' : ''}></td>
          <td style="text-align:center"><input type="checkbox" class="im-c-per" ${c.sendSplit ? 'checked' : ''} disabled title="Split invoices always go one per mail"></td>
          <td><input class="filter-input im-c-manual" value="${esc(c.manualSender || '')}" placeholder="—"></td>
          <td><input class="filter-input im-c-notes" value="${esc(c.notes || '')}"></td>
          <td><button class="btn btn-primary btn-xs im-c-save" disabled>Save</button></td>
        </tr>`).join('')}</tbody>
    </table></div>`;

  body.querySelectorAll('tr[data-name]').forEach(tr => {
    const save = tr.querySelector('.im-c-save');
    const split = tr.querySelector('.im-c-split'), per = tr.querySelector('.im-c-per');
    const dirty = () => { save.disabled = false; save.textContent = 'Save'; IM.dirtyContacts.add(tr.dataset.name); tr.classList.add('im-row-dirty'); };
    tr.querySelectorAll('textarea, input').forEach(el => el.addEventListener('input', dirty));
    split.onchange = () => { per.checked = split.checked; dirty(); };
    tr.querySelector('.im-c-hist')?.addEventListener('click', e => { e.preventDefault(); showImContactHistory(tr.dataset.name); });
    save.onclick = async () => {
      save.disabled = true; save.textContent = 'Saving…';
      const old = IM.contacts.find(c => c.customerName === tr.dataset.name);
      try {
        const res = await api('/api/invoice-mail/contacts', 'PUT', {
          customerName: tr.dataset.name,
          to: tr.querySelector('.im-c-to')?.value ?? (old?.to || ''),
          cc: tr.querySelector('.im-c-cc')?.value ?? (old?.cc || ''),
          sendSplit: split.checked, mailPerSplit: per.checked,
          notes: tr.querySelector('.im-c-notes').value,
          manualSender: tr.querySelector('.im-c-manual').value,
        });
        const i = IM.contacts.findIndex(c => c.customerName === tr.dataset.name);
        if (i >= 0 && res.data) IM.contacts[i] = res.data;
        // Show what was stored: lower-cased, de-duplicated, names from an Outlook paste dropped.
        IM.dirtyContacts.delete(tr.dataset.name);
        // Switching to or from manual mailing changes the row's layout, so draw the table again.
        if (res.data && !!res.data.manualSender !== !!old?.manualSender) {
          showToast('Saved ' + tr.dataset.name, 'success');
          renderImContacts();
          return;
        }
        if (res.data && tr.querySelector('.im-c-to')) {
          tr.querySelector('.im-c-to').value = res.data.to || '';
          tr.querySelector('.im-c-cc').value = res.data.cc || '';
        }
        tr.classList.remove('im-row-dirty');
        showToast('Saved ' + tr.dataset.name, 'success');
        save.textContent = 'Saved ✓';
      } catch (e) {
        showToast(e.message, 'error');
        save.disabled = false; save.textContent = 'Save';
      }
    };
  });
}

/** Quick edit of one customer's addresses from the queue. */
async function editImContact(customerName, after) {
  if (!IM.contacts.length) {
    try { IM.contacts = (await api('/api/invoice-mail/contacts')).data || []; } catch (e) { /* fall through with defaults */ }
  }
  const c = IM.contacts.find(x => x.customerName.toLowerCase() === customerName.toLowerCase())
    || { customerName, sendSplit: false, mailPerSplit: false };
  showModal(`Email for ${customerName}`, `
    <div class="im-form">
      <label>To</label><input class="filter-input im-wide" id="imQTo" value="${esc(c.to || '')}" placeholder="ap@customer.com, buyer@customer.com">
      <label>CC</label><input class="filter-input im-wide" id="imQCc" value="${esc(c.cc || '')}">
      <label>Split</label><label class="im-inline"><input type="checkbox" id="imQSplit" ${c.sendSplit ? 'checked' : ''}> Send PO-wise split invoices instead of the plain invoice</label>
    </div>`,
    [{ label: 'Cancel', cls: 'btn-outline', close: true }, { label: 'Save', cls: 'btn-primary', id: 'imQSave' }]);
  id('imQSave').onclick = async () => {
    try {
      const res = await api('/api/invoice-mail/contacts', 'PUT', {
        customerName, to: id('imQTo').value, cc: id('imQCc').value,
        sendSplit: id('imQSplit').checked, mailPerSplit: c.mailPerSplit, notes: c.notes || null,
        manualSender: c.manualSender || null,
      });
      const i = IM.contacts.findIndex(x => x.customerName.toLowerCase() === customerName.toLowerCase());
      if (i >= 0) IM.contacts[i] = res.data; else IM.contacts.push(res.data);
      showToast('Saved', 'success');
      closeModal();
      after?.();
    } catch (e) {
      showToast(e.message, 'error');
    }
  };
}

async function showImContactHistory(name) {
  let list;
  try { list = (await api(`/api/invoice-mail/contacts/history?customer=${encodeURIComponent(name)}`)).data || []; }
  catch (e) { showToast(e.message, 'error'); return; }
  const diff = (o, n) => (o || '') === (n || '') ? esc(n || '—')
    : `<s class="im-sub">${esc(o || '—')}</s><br>${esc(n || '—')}`;
  showModal(`Address history — ${name}`, !list.length ? `<div class="empty-state">No changes recorded.</div>` : `
    <div class="im-table-wrap"><table class="im-table">
      <thead><tr><th>When</th><th>To</th><th>CC</th><th>Other</th><th>By</th></tr></thead>
      <tbody>${list.map(h => `<tr>
        <td style="white-space:nowrap">${esc(imDateTime(h.changedAt))}</td>
        <td>${diff(h.oldTo, h.newTo)}</td><td>${diff(h.oldCc, h.newCc)}</td>
        <td class="im-sub">${esc(h.otherChanges || '')}</td><td>${esc(h.changedBy || '')}</td></tr>`).join('')}</tbody>
    </table></div>`, [{ label: 'Close', cls: 'btn-outline', close: true }], { wide: true });
}

function exportImContacts() {
  const cell = v => `"${String(v ?? '').replace(/"/g, '""')}"`;
  const rows = [['Customer', 'Tally ledger', 'To', 'CC', 'Split', 'One mail per split', 'Sent manually by', 'Notes', 'Saved', 'Saved by']]
    .concat(IM.contacts.filter(c => c.saved).map(c => [c.customerName, c.tallyName, c.to, c.cc,
      c.sendSplit ? 'yes' : 'no', c.mailPerSplit ? 'yes' : 'no', c.manualSender, c.notes, imDateTime(c.updatedAt), c.updatedBy]));
  const blob = new Blob(['\ufeff' + rows.map(r => r.map(cell).join(',')).join('\r\n')], { type: 'text/csv;charset=utf-8' });
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = `customer-invoice-emails-${imIso(new Date())}.csv`;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1000);
}

// ── template ──────────────────────────────────────────────────────

async function loadImTemplate() {
  const c = id('imContent');
  c.innerHTML = `<div class="empty-state">Loading…</div>`;
  let t;
  try {
    t = (await api('/api/invoice-mail/template')).data;
  } catch (e) {
    c.innerHTML = `<div class="alert alert-error" style="display:block">${esc(e.message)}</div>`;
    return;
  }
  imBanner(t);
  c.innerHTML = `
    <div class="im-template">
      <div>
        <div class="im-form">
          <label>From</label><div class="im-sub" style="padding-top:6px">${esc(t.from)}</div>
          <label>Subject</label><div class="im-sub" style="padding-top:6px">The invoice file name, e.g. “INV 26247 TRILLIUM VALVES USA SEA”</div>
          <label for="imTBody">Message</label>
          <textarea class="filter-input im-wide im-ta-big" id="imTBody" rows="11">${esc(t.body || '')}</textarea>
          <label for="imTSig">Signature</label>
          <textarea class="filter-input im-wide im-ta-big" id="imTSig" rows="6">${esc(t.signature || '')}</textarea>
          <label for="imTCc">Always CC</label>
          <input class="filter-input im-wide" id="imTCc" value="${esc(t.defaultCc || '')}" placeholder="added to every invoice mail, e.g. accounts@ameyaengineers.com">
          <label for="imTHol">Holidays</label>
          <div>
            <textarea class="filter-input im-wide" id="imTHol" rows="6" placeholder="One per line, e.g.&#10;09-11-2026 Diwali Padwa&#10;10-11-2026 Bhaubeej">${esc(t.holidays || '')}</textarea>
            <div class="im-sub" style="margin-top:4px">The Trillium UK monthly mail is not sent on Saturdays, Sundays or these days; it goes on the next working day. ${esc(t.monthlyNext || '')}.</div>
          </div>
        </div>
        <div style="display:flex;justify-content:flex-end;margin-top:10px">
          <button class="btn btn-primary btn-sm" id="imTSave">Save template</button>
        </div>
      </div>
      <div>
        <div class="im-help">
          <strong>Placeholders</strong>
          <div class="im-sub" style="margin-bottom:6px">Click one to insert it where the cursor is.</div>
          <div><code class="im-ph">{customer}</code> customer name</div>
          <div><code class="im-ph">{invoiceNo}</code> invoice number</div>
          <div><code class="im-ph">{invoiceDate}</code> invoice date</div>
          <div><code class="im-ph">{dlNo}</code> dispatch list number</div>
          <div><code class="im-ph">{currency}</code> <code class="im-ph">{amount}</code> invoice value</div>
          <div><code class="im-ph">{attachments}</code> attached file names</div>
          <div><code class="im-ph">{subject}</code> mail subject</div>
          <p class="im-sub">Plain text keeps its line breaks. To use a formatted Outlook signature, paste its HTML (starting with &lt;) into the signature box.</p>
        </div>
      </div>
    </div>`;
  // Grow each box to its text so the whole message is visible without scrolling inside it.
  const fit = ta => { ta.style.height = 'auto'; ta.style.height = (ta.scrollHeight + 4) + 'px'; };
  let lastBox = id('imTBody');
  ['imTBody', 'imTSig'].forEach(k => {
    const ta = id(k);
    fit(ta);
    ta.addEventListener('input', () => fit(ta));
    ta.addEventListener('focus', () => { lastBox = ta; });
  });
  c.querySelectorAll('.im-ph').forEach(ph => ph.onclick = () => {
    const ta = lastBox, at = ta.selectionStart ?? ta.value.length;
    ta.value = ta.value.slice(0, at) + ph.textContent + ta.value.slice(ta.selectionEnd ?? at);
    ta.focus();
    ta.selectionStart = ta.selectionEnd = at + ph.textContent.length;
    fit(ta);
  });
  id('imTSave').onclick = async () => {
    try {
      await api('/api/invoice-mail/template', 'PUT', {
        body: id('imTBody').value, signature: id('imTSig').value, defaultCc: id('imTCc').value,
        holidays: id('imTHol').value,
      });
      showToast('Template saved', 'success');
      loadImTemplate();   // refreshes when the next monthly mail goes
    } catch (e) {
      showToast(e.message, 'error');
    }
  };
}

// ── sent log ──────────────────────────────────────────────────────

async function loadImLog() {
  const c = id('imContent');
  c.innerHTML = `<div class="empty-state">Loading…</div>`;
  try {
    const log = (await api('/api/invoice-mail/log')).data || [];
    const tracking = IM.mailbox?.deliveryTracking;
    c.innerHTML = `
      <div class="im-toolbar">
        <span class="im-sub">${tracking
          ? 'Delivery reports are read from the accounts inbox every 3 minutes. Confirmations are filed in the Outlook folder “Invoice delivery reports”; bounces stay in the inbox.'
          : 'Delivery reports are off until the mailbox is reconnected (button at the top right).'}</span>
        ${tracking ? `<button class="btn btn-outline btn-xs" id="imCheckDelivery" style="margin-left:auto">⟳ Check reports now</button>` : ''}
      </div>` + (!log.length ? `<div class="empty-state">No mails sent yet.</div>` : `
      <div class="im-count">Latest ${log.length} mail attempt(s)</div>
      <div class="im-table-wrap"><table class="im-table">
        <thead><tr><th>When</th><th>Invoice</th><th>Subject</th><th>Sent to</th><th>Delivery</th><th>By</th></tr></thead>
        <tbody>${log.map(l => `
          <tr>
            <td style="white-space:nowrap">${esc(imDateTime(l.sentAt))}</td>
            <td><strong>${esc(l.invoiceNumber || '')}</strong><div class="im-sub">${esc(l.woNumber || '')}</div></td>
            <td>${esc(l.subject)}<div class="im-sub">${esc(l.attachments || '')}</div></td>
            <td><div class="im-addr">${esc(l.to)}</div>${l.cc ? `<div class="im-sub im-addr">cc ${esc(l.cc)}</div>` : ''}
                ${l.testMode ? `<div class="im-sub">customer: ${esc(l.intendedTo || '—')}</div>` : ''}</td>
            <td>${l.status === 'SENT'
                  ? (l.testMode ? '<span class="im-chip im-chip-amber">Test</span>'
                     : imDeliveryChip(l.delivery, l.deliveryDetail) + (l.delivery && l.delivery !== 'NO_BOUNCE' ? imRecipients(l.recipients) : ''))
                  : `<span class="im-chip im-chip-red">Not sent</span><div class="im-sub" style="color:var(--red)">${esc(l.error || '')}</div>`}</td>
            <td>${esc(l.sentBy || '')}</td>
          </tr>`).join('')}</tbody>
      </table></div>`);
    id('imCheckDelivery')?.addEventListener('click', async e => {
      e.target.disabled = true; e.target.textContent = 'Checking…';
      try {
        const n = (await api('/api/invoice-mail/delivery/check', 'POST')).data;
        showToast(n ? `${n} mail(s) updated` : 'No new delivery reports', n ? 'success' : 'info');
      } catch (err) { showToast(err.message, 'error'); }
      loadImLog();
    });
  } catch (e) {
    c.innerHTML = `<div class="alert alert-error" style="display:block">${esc(e.message)}</div>`;
  }
}

// ── scheduled sending ─────────────────────────────────────────────

function openImSchedule() {
  const picked = [...document.querySelectorAll('.im-pick:checked')].map(c => Number(c.value));
  const t = new Date(); t.setDate(t.getDate() + 1);
  const local = `${imIso(t)}T10:00`;
  showModal('Schedule invoice mails', `
    <div class="im-form">
      <label for="imSchAt">Send at</label>
      <input type="datetime-local" class="filter-select im-wide" id="imSchAt" value="${local}">
      <label>Invoices</label>
      <div>
        <label class="im-inline"><input type="radio" name="imSchMode" value="SELECTED" ${picked.length ? 'checked' : 'disabled'}>
          The ${picked.length} invoice(s) ticked in the list</label>
        <label class="im-inline"><input type="radio" name="imSchMode" value="ALL_READY" ${picked.length ? '' : 'checked'}>
          Every invoice that is ready and not yet mailed at that time, invoice dated</label>
        <div class="im-inline" style="padding-left:22px">
          <input type="date" class="filter-select" id="imSchFrom" value="${esc(IM.filter.from || '')}"> to
          <input type="date" class="filter-select" id="imSchTo" value="${esc(IM.filter.to || imIso(new Date()))}">
        </div>
      </div>
      <label for="imSchNote">Note</label>
      <input class="filter-input im-wide" id="imSchNote" placeholder="optional, e.g. Month-end batch">
    </div>
    <p class="im-sub">Each invoice goes to its customer's saved addresses with the original or split PDFs, exactly as
      "Send selected" would. Invoices without an email address or with splits still to generate are skipped and listed in the result.
      The server must be running at that time; if it was off, the batch goes out as soon as it is back.</p>`,
    [{ label: 'Cancel', cls: 'btn-outline', close: true }, { label: '🕒 Schedule', cls: 'btn-primary', id: 'imSchSave' }]);
  id('imSchSave').onclick = async () => {
    const mode = document.querySelector('input[name="imSchMode"]:checked')?.value;
    const at = id('imSchAt').value;
    try {
      await api('/api/invoice-mail/schedules', 'POST', {
        runAt: at, mode, workOrderIds: mode === 'SELECTED' ? picked : null,
        from: id('imSchFrom').value || null, to: id('imSchTo').value || null, note: id('imSchNote').value,
      });
      closeModal();
      showToast('Scheduled for ' + imDateTime(at), 'success');
      document.querySelector('.im-tab[data-imtab="schedules"]')?.click();
    } catch (e) {
      showToast(e.message, 'error');
    }
  };
}

async function loadImSchedules() {
  const c = id('imContent');
  c.innerHTML = `<div class="empty-state">Loading…</div>`;
  try {
    const list = (await api('/api/invoice-mail/schedules')).data || [];
    const chip = st => ({
      SCHEDULED: '<span class="im-chip">Scheduled</span>',
      RUNNING: '<span class="im-chip im-chip-amber">Sending…</span>',
      DONE: '<span class="im-chip im-chip-green">Done</span>',
      CANCELLED: '<span class="im-chip im-chip-grey">Cancelled</span>',
      FAILED: '<span class="im-chip im-chip-red">Failed</span>',
    }[st] || esc(st));
    c.innerHTML = `
      <div class="im-toolbar"><span class="im-sub">Batches go out within a minute of their time.
        Use 🕒 Schedule on the "Invoices to send" tab to add one.</span>
        <button class="btn btn-outline btn-xs" id="imSchRefresh" style="margin-left:auto">⟳ Refresh</button></div>
      ${!list.length ? `<div class="empty-state">Nothing scheduled.</div>` : `
      <div class="im-table-wrap"><table class="im-table">
        <thead><tr><th>Send at</th><th>Invoices</th><th>Status</th><th>Result</th><th>Scheduled by</th><th></th></tr></thead>
        <tbody>${list.map(s => `
          <tr>
            <td style="white-space:nowrap"><strong>${esc(imDateTime(s.runAt))}</strong>${s.note ? `<div class="im-sub">${esc(s.note)}</div>` : ''}</td>
            <td>${s.mode === 'SELECTED'
                  ? `${s.invoiceCount} selected<div class="im-sub">${esc((s.invoices || []).slice(0, 6).join(' · '))}${s.invoiceCount > 6 ? ' …' : ''}</div>`
                  : `All ready &amp; unsent<div class="im-sub">invoice dates ${esc(formatDate(s.from))} – ${esc(formatDate(s.to))}</div>`}</td>
            <td>${chip(s.status)}</td>
            <td>${esc(s.summary || '')}
              ${(s.results || []).length ? `<details><summary class="im-sub" style="cursor:pointer">details</summary>
                ${s.results.map(r => `<div class="im-sub" style="color:${r.ok ? 'var(--green)' : 'var(--red)'}">${esc(r.woNumber)} — ${esc(r.message || '')}</div>`).join('')}
              </details>` : ''}</td>
            <td>${esc(s.createdBy || '')}<div class="im-sub">${esc(imDateTime(s.createdAt))}</div></td>
            <td>${s.status === 'SCHEDULED' ? `<button class="btn btn-outline btn-xs im-sch-cancel" data-id="${s.id}">Cancel</button>` : ''}</td>
          </tr>`).join('')}</tbody>
      </table></div>`}`;
    id('imSchRefresh').onclick = loadImSchedules;
    c.querySelectorAll('.im-sch-cancel').forEach(b => b.onclick = async () => {
      if (!confirm('Cancel this scheduled batch?')) return;
      try { await api(`/api/invoice-mail/schedules/${b.dataset.id}`, 'DELETE'); showToast('Cancelled', 'info'); }
      catch (e) { showToast(e.message, 'error'); }
      loadImSchedules();
    });
  } catch (e) {
    c.innerHTML = `<div class="alert alert-error" style="display:block">${esc(e.message)}</div>`;
  }
}
