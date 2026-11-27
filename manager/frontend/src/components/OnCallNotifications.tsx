import { Volume2, VolumeX, X } from 'lucide-react';
import { useEffect, useRef, useState, type MouseEvent } from 'react';
import type { InboxNotification, IncidentPage } from '../lib/huntApi';
import { incidentIdFromHash, incidentRoutes } from '../views/IncidentInbox';

function receiptCursor(notification: InboxNotification) {
  const { receivedAt, incidentId } = notification;
  const millis = Date.parse(receivedAt);
  if (!Number.isFinite(millis) || !incidentIdFromHash('#incident/' + incidentId)) return '';
  // Preserve the server's sub-millisecond ordering before comparing the UUID tie-breaker.
  const fraction = (receivedAt.match(/\.(\d+)/)?.[1] ?? '').padEnd(9, '0');
  return new Date(millis).toISOString().slice(0, -1) + fraction.slice(3, 9) + 'Z/' + incidentId.toLowerCase();
}

function ring(context: AudioContext) {
  const note = context.createOscillator();
  const envelope = context.createGain();
  const now = context.currentTime;
  note.frequency.setValueAtTime(660, now);
  note.frequency.setValueAtTime(880, now + 0.14);
  envelope.gain.setValueAtTime(0, now);
  envelope.gain.linearRampToValueAtTime(0.1, now + 0.02);
  envelope.gain.exponentialRampToValueAtTime(0.001, now + 0.38);
  note.connect(envelope);
  envelope.connect(context.destination);
  note.onended = () => { note.disconnect(); envelope.disconnect(); };
  note.start(now);
  note.stop(now + 0.4);
}

function closeAudio(context: AudioContext | null) {
  if (!context || context.state === 'closed') return;
  context.onstatechange = null;
  void context.close().catch(() => {});
}

export function OnCallNotifications({ userKey, page, onOpen }: {
  userKey: string; page?: IncidentPage; onOpen: (hash: string) => void;
}) {
  const storageKey = 'castrelyx.oncall.cursor.' + userKey;
  const cursor = useRef('');
  const initialized = useRef(false);
  const audio = useRef<AudioContext | null>(null);
  const [sound, setSound] = useState(false);
  const [audioError, setAudioError] = useState('');
  const [notice, setNotice] = useState<InboxNotification | null>(null);
  const channel = page?.notificationChannel;
  const latest = page?.latestInboxNotification;

  useEffect(() => {
    try { cursor.current = window.sessionStorage.getItem(storageKey) ?? ''; } catch { /* Storage can be disabled. */ }
  }, [storageKey]);
  useEffect(() => {
    if (channel !== 'CASTRELYX' || !page) {
      setNotice(null);
      if (page) {
        initialized.current = false;
        closeAudio(audio.current);
        audio.current = null;
        setSound(false);
        setAudioError('');
      }
      return;
    }
    const wasListening = initialized.current;
    initialized.current = true;
    const next = latest && receiptCursor(latest);
    if (!latest || !next || next <= cursor.current) {
      setNotice(active => active?.incidentId === latest?.incidentId ? active : null);
      return;
    }
    cursor.current = next;
    try { window.sessionStorage.setItem(storageKey, next); } catch { /* The in-memory cursor still applies. */ }
    // The first snapshot represents the backlog already counted by the persistent inbox bell.
    if (!wasListening) return;
    setNotice(latest);
    if (audio.current?.state === 'running') {
      try { ring(audio.current); } catch { setAudioError('알림음을 재생하지 못했습니다.'); }
    }
  }, [channel, latest, page, storageKey]);

  useEffect(() => () => {
    closeAudio(audio.current);
    audio.current = null;
  }, []);

  async function toggleSound() {
    setAudioError('');
    let context = audio.current;
    if (context?.state === 'running') {
      audio.current = null;
      setSound(false);
      closeAudio(context);
      return;
    }
    if (!window.AudioContext) {
      setAudioError('이 브라우저에서 당직 알림음을 사용할 수 없습니다.');
      return;
    }
    try {
      context ??= new AudioContext();
      audio.current = context;
      context.onstatechange = () => { if (audio.current === context) setSound(context?.state === 'running'); };
      await context.resume();
      if (audio.current === context) setSound(context.state === 'running');
    } catch {
      if (audio.current === context) {
        setSound(false);
        setAudioError('당직 알림음을 켜지 못했습니다. 브라우저 소리 설정을 확인하세요.');
      }
    }
  }

  function follow(event: MouseEvent<HTMLAnchorElement>, hash: string) {
    if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button !== 0) return;
    event.preventDefault();
    setNotice(null);
    onOpen(hash);
  }

  if (!page || channel !== 'CASTRELYX') return null;
  const soundLabel = sound ? '이 탭의 당직 알림음 끄기' : '이 탭의 당직 알림음 켜기';
  const href = notice ? '#incident/' + notice.incidentId : '';
  return <>
    <button type="button" className="cc-icon-button cc-oncall-sound" aria-label={soundLabel} title={soundLabel}
      aria-pressed={sound} onClick={() => void toggleSound()}>
      {sound ? <Volume2 size={18} aria-hidden="true" /> : <VolumeX size={18} aria-hidden="true" />}
    </button>
    {audioError && <span className="cc-oncall-sound-error" role="status">{audioError}</span>}
    {notice && <aside className="cc-oncall-notice" aria-label="새 P1 당직 알림">
      <div role="alert"><strong>새 P1 당직 알림</strong>
        <a href={href} onClick={event => follow(event, href)}>{notice.title}</a></div>
      <a className="cc-oncall-count" href={incidentRoutes.inbox} onClick={event => follow(event, incidentRoutes.inbox)}>미확인 사건 {page.openCount}건 보기</a>
      <button type="button" className="cc-icon-button" aria-label="당직 알림 닫기" onClick={() => setNotice(null)}><X size={16} aria-hidden="true" /></button>
    </aside>}
  </>;
}
