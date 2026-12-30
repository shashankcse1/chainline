import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { ApiService } from '../api.service';

interface StepView {
  stepId: string;
  status: string;
  attempt?: number;
  error?: string | null;
  input?: Record<string, unknown> | null;
  output?: unknown;
}

interface RunView {
  id: string;
  workflowId: string;
  status: string;
  error?: string | null;
  currentStepId?: string | null;
  failedStepId?: string | null;
  input?: unknown;
  steps: StepView[];
}

interface ConnectionRow {
  id: string;
  config?: { baseUrl?: string };
}

interface AuditRow {
  action: string;
  entityId?: string | null;
  detail?: { attempt?: number; error?: string | null };
}

@Component({
  imports: [FormsModule, RouterLink],
  template: `
    <p><a routerLink="/runs">Back to runs</a></p>
    @if (loading()) {
      <section class="panel"><p class="muted">Loading run.</p></section>
    } @else if (!run()) {
      <section class="panel"><p>Run not found.</p></section>
    } @else {
      <section class="panel">
        <h2>{{ run()!.id }}</h2>
        <p class="run-meta">
          <a [routerLink]="['/workflows', run()!.workflowId]">{{ run()!.workflowId }}</a>
          <span class="status" [class]="run()!.status">{{ run()!.status }}</span>
        </p>
        @if (run()!.status === 'failed') {
          <p class="banner error">
            Failed at {{ run()!.failedStepId || 'an unknown step' }}.
            {{ run()!.error || 'No error text was stored.' }}
          </p>
        } @else if (run()!.error) {
          <p>{{ run()!.error }}</p>
        }
        <div class="row">
          <button class="secondary" type="button" (click)="control('pause')">Pause</button>
          <button class="secondary" type="button" (click)="control('resume')">Resume</button>
          <button class="danger" type="button" (click)="control('cancel')">Cancel</button>
          @if (run()!.status === 'succeeded') {
            <button type="button" (click)="retrigger()">Retrigger</button>
          }
          <button class="secondary" type="button" (click)="reload()">Refresh</button>
        </div>
        @if (run()!.status === 'succeeded') {
          <p class="muted">Retrigger starts a new run of this workflow with the stored input.</p>
        }
        @if (retriggerError()) {
          <p class="banner error">{{ retriggerError() }}</p>
        }
      </section>

      <section class="panel">
        <h2>Run input</h2>
        <pre>{{ stringify(run()!.input) }}</pre>
      </section>

      <section class="panel">
        <h2>Orchestration</h2>
        @if (run()!.steps.length === 0) {
          <p class="muted">No step checkpoints yet.</p>
        } @else {
          <div class="step-list">
            @for (step of run()!.steps; track step.stepId) {
              <article class="step-card" [class.failed-step]="step.status === 'failed' || step.stepId === run()!.failedStepId">
                <div class="row">
                  <strong>{{ step.stepId }}</strong>
                  <span class="status" [class]="step.status">{{ step.status }}</span>
                  <span class="muted">{{ step.attempt || 0 }} attempt{{ (step.attempt || 0) === 1 ? '' : 's' }}</span>
                </div>
                <p class="muted">Endpoint</p>
                <pre>{{ endpoint(step) }}</pre>
                <div class="step-io">
                  <div>
                    <p class="muted">Payload</p>
                    <pre>{{ payloadText(step) }}</pre>
                  </div>
                  <div>
                    <p class="muted">Result</p>
                    <pre>{{ step.error || stringify(step.output) }}</pre>
                  </div>
                </div>
              </article>
            }
          </div>
        }
      </section>

      <section class="panel">
        <h2>Retries</h2>
        @if (retries().length === 0) {
          <p class="muted">No retry events for this run.</p>
        } @else {
          <table>
            <thead><tr><th>Step</th><th>Attempt</th><th>Error</th></tr></thead>
            <tbody>
              @for (event of retries(); track $index) {
                <tr>
                  <td data-label="Step">{{ event.entityId }}</td>
                  <td data-label="Attempt">{{ event.detail?.attempt || '—' }}</td>
                  <td data-label="Error">{{ event.detail?.error || '—' }}</td>
                </tr>
              }
            </tbody>
          </table>
        }
      </section>

      <section class="panel stack">
        <h2>Callback</h2>
        <label>Payload JSON <textarea [(ngModel)]="callback" name="callback"></textarea></label>
        <button type="button" (click)="sendCallback()">Send callback</button>
      </section>
    }
  `,
  styles: [`
    .run-meta { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
    .step-list { display: grid; gap: 14px; }
    .step-card { border: 1px solid #eee7db; border-radius: 12px; padding: 12px; }
    .step-card p { margin: 10px 0 6px; }
    .step-io { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
    @media (max-width: 720px) {
      .step-io { grid-template-columns: 1fr; }
    }
  `],
})
export class RunDetailPage implements OnInit {
  private readonly api = inject(ApiService);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  readonly run = signal<RunView | null>(null);
  readonly retries = signal<AuditRow[]>([]);
  readonly loading = signal(true);
  readonly retriggerError = signal('');
  private readonly baseUrls = signal<Record<string, string>>({});
  callback = '{\n  "ticket": "cb-9"\n}';

  ngOnInit(): void {
    this.reload();
  }

  reload(): void {
    const id = this.route.snapshot.paramMap.get('id') ?? '';
    this.loading.set(true);
    this.api.get<ConnectionRow[]>('/api/connections').subscribe({
      next: (rows) => {
        const urls: Record<string, string> = {};
        for (const row of rows) {
          if (row.config?.baseUrl) {
            urls[row.id] = row.config.baseUrl;
          }
        }
        this.baseUrls.set(urls);
      },
    });
    this.api.get<RunView>(`/api/runs/${id}`).subscribe({
      next: (run) => {
        this.run.set(run);
        this.loading.set(false);
        this.api.get<AuditRow[]>(`/api/audit/runs/${id}`).subscribe({
          next: (events) => this.retries.set(events.filter((event) => event.action === 'step.retry')),
        });
      },
      error: () => this.loading.set(false),
    });
  }

  retrigger(): void {
    const run = this.run();
    if (!run || run.status !== 'succeeded') return;
    this.retriggerError.set('');
    this.api.post<{ id?: string }>(`/api/runs/${run.id}`, { action: 'retrigger' }).subscribe({
      next: (started) => {
        if (started?.id) {
          void this.router.navigate(['/runs', started.id]).then(() => this.reload());
        } else {
          this.retriggerError.set('Retrigger did not return a new run id.');
        }
      },
      error: (err: Error) => this.retriggerError.set(err.message),
    });
  }

  control(action: string): void {
    const id = this.run()?.id;
    if (!id) return;
    this.api.post(`/api/runs/${id}`, { action }).subscribe({ next: () => this.reload() });
  }

  sendCallback(): void {
    const id = this.run()?.id;
    if (!id) return;
    this.api.post(`/api/runs/${id}`, { action: 'callback', payload: JSON.parse(this.callback) }).subscribe({
      next: () => this.reload(),
    });
  }

  stringify(value: unknown): string {
    return JSON.stringify(value ?? {}, null, 2);
  }

  endpoint(step: StepView): string {
    const input = step.input ?? {};
    const method = typeof input['method'] === 'string' ? input['method'] : '';
    const path = typeof input['path'] === 'string' ? input['path'] : '';
    const connectionId = typeof input['connectionId'] === 'string' ? input['connectionId'] : '';
    const base = connectionId ? this.baseUrls()[connectionId] : '';
    if (method || path) {
      const target = base && path ? `${base.replace(/\/$/, '')}${path.startsWith('/') ? path : `/${path}`}` : path || base;
      const query = input['query'] && typeof input['query'] === 'object'
        ? `?${new URLSearchParams(Object.entries(input['query'] as Record<string, unknown>).map(([key, value]) => [key, String(value)])).toString()}`
        : '';
      return [method, `${target || connectionId}${query}`].filter(Boolean).join(' ');
    }
    if (typeof input['sql'] === 'string') {
      return input['sql'];
    }
    if (typeof input['scriptId'] === 'string') {
      return `script ${input['scriptId']}`;
    }
    if (typeof input['operation'] === 'string' && path) {
      return `${input['operation']} ${path}`;
    }
    const type = typeof input['type'] === 'string' ? input['type'] : 'step';
    return connectionId ? `${type} ${connectionId}` : type;
  }

  payload(step: StepView): unknown {
    const input = step.input ?? {};
    if (input['body'] !== undefined) {
      return input['body'];
    }
    if (input['args'] !== undefined) {
      return input['args'];
    }
    if (input['query'] !== undefined) {
      return input['query'];
    }
    if (input['content'] !== undefined) {
      return input['content'];
    }
    if (input['values'] !== undefined) {
      return input['values'];
    }
    if (input['variables'] !== undefined) {
      return input['variables'];
    }
    return null;
  }

  payloadText(step: StepView): string {
    const value = this.payload(step);
    return value == null ? 'No request body' : this.stringify(value);
  }
}
