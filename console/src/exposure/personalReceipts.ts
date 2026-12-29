import {
  type CardItem,
  type Delivery,
  type Pilot,
  type ReceiptInput,
  receipt,
  uncertain,
} from '../api/personal';
import { toApiError } from '../api/errors';
import { exposureEpoch, onExposureRevoked } from './identity';

interface Entry {
  id: string;
  body: ReceiptInput;
  expires: number;
  attempts: number;
  waiting: boolean;
  due: number;
  done: boolean;
  controller?: AbortController;
  confirmed?: () => void;
}

/** 本人回执只驻留当前身份的内存。未知结果只能先 GET 核对，不能改号补写。 */
export class PersonalReceipts {
  private entries = new Map<string, Entry>();
  private timer?: ReturnType<typeof setTimeout>;
  private stopListening: () => void;
  private stopped = false;
  private running = false;
  private rejected = 0;
  constructor(
    private readonly pilot: Pilot,
    private readonly report: (count: number, failed: number) => void,
    private readonly revoked: () => void,
  ) {
    this.stopListening = onExposureRevoked(() => this.close());
    window.addEventListener('online', this.wake);
  }
  private valid() {
    return !this.stopped && this.pilot.epoch === exposureEpoch();
  }
  private wake = () => {
    void this.drain();
  };
  private notify() {
    this.report([...this.entries.values()].filter((e) => !e.done).length, this.rejected);
  }
  enqueue(view: Delivery, item: CardItem, kind: 'CLICK' | 'VISIBLE', confirmed?: () => void) {
    const now = Date.now();
    if (
      !this.valid() ||
      !view.measurable ||
      !item.receiptRef ||
      !view.expiresAt ||
      view.expiresAt <= now
    )
      return false;
    this.prune(now);
    const key = kind + item.exposureId;
    if (this.entries.has(key)) return true;
    if (this.entries.size >= 100) {
      this.rejected++;
      this.notify();
      return false;
    }
    const base = {
      exposureId: item.exposureId,
      receiptRef: item.receiptRef,
      policyVersion: view.policyVersion,
    };
    // 只在完整前台区间达标后登记已证实的保守下限。
    const body: ReceiptInput =
      kind === 'CLICK'
        ? { ...base, kind }
        : {
            ...base,
            kind,
            visible: true,
            focused: true,
            minRatioBps: view.minRatioBps,
            durationMs: view.minDurationMs,
          };
    this.entries.set(key, {
      id: crypto.randomUUID(),
      body,
      expires: view.expiresAt,
      attempts: 0,
      waiting: false,
      due: now,
      done: false,
      confirmed,
    });
    this.notify();
    this.wake();
    return true;
  }
  forget(item: CardItem) {
    for (const kind of ['CLICK', 'VISIBLE']) {
      const key = kind + item.exposureId;
      this.entries.get(key)?.controller?.abort();
      this.entries.delete(key);
    }
    this.notify();
  }
  private prune(now: number) {
    for (const [key, e] of this.entries) {
      if (now >= e.expires) {
        e.controller?.abort();
        if (!e.done) this.rejected++;
        this.entries.delete(key);
      }
    }
  }
  private async drain() {
    if (!this.valid() || this.running) return;
    clearTimeout(this.timer);
    this.running = true;
    try {
      this.prune(Date.now());
      for (const [key, e] of this.entries) {
        if (!this.valid() || !navigator.onLine) break;
        if (e.done || e.due > Date.now() || e.expires <= Date.now()) continue;
        const controller = (e.controller = new AbortController());
        e.attempts++;
        const reading = e.waiting;
        e.waiting = true;
        try {
          const result = await receipt(this.pilot, e.id, e.body, reading, controller.signal);
          if (!this.valid() || controller.signal.aborted || !this.entries.has(key)) continue;
          if (result.state !== 'PENDING') {
            e.done = true;
            if (result.qualified) e.confirmed?.();
            else this.rejected++;
            e.confirmed = undefined;
          }
        } catch (error) {
          if (!this.valid() || controller.signal.aborted) continue;
          const info = toApiError(error);
          if (info.status === 403 || info.status === 401) {
            this.close();
            this.revoked();
            return;
          }
          if (reading && info.status === 404) {
            // 原号无记录，受理结果仍未知。下次仅以原号、原证据补交。
            e.waiting = false;
          } else if (!uncertain(error)) {
            e.done = true;
            this.rejected++;
          }
        } finally {
          e.controller = undefined;
          if (!e.done && e.attempts >= 8) {
            e.done = true;
            this.rejected++;
          }
          e.due = Date.now() + Math.min(10000, 500 * 2 ** (e.attempts - 1));
        }
      }
    } finally {
      this.running = false;
      if (this.valid()) {
        this.prune(Date.now());
        this.notify();
        const next = [...this.entries.values()].filter((e) => !e.done);
        if (next.length) {
          const at = Math.min(
            ...next.map((e) => (navigator.onLine ? Math.min(e.due, e.expires) : e.expires)),
          );
          this.timer = setTimeout(this.wake, Math.max(20, at - Date.now()));
        }
      }
    }
  }
  close() {
    if (this.stopped) return;
    this.stopped = true;
    this.stopListening();
    window.removeEventListener('online', this.wake);
    clearTimeout(this.timer);
    this.entries.forEach((e) => e.controller?.abort());
    this.entries.clear();
  }
}
