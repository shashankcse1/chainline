import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { ApiService } from '../api.service';

interface RunView {
  id: string;
  workflowId: string;
  status: string;
  error?: string | null;
  currentStepId?: string | null;
  failedStepId?: string | null;
  steps: Array<{
    stepId: string;
    status: string;
    attempt?: number;
    error?: string | null;
    output?: unknown;
  }>;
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
        <p>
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
          <button class="secondary" type="button" (click)="reload()">Refresh</button>
        </div>
      </section>

      <section class="panel">
        <h2>Orchestration</h2>
        @if (run()!.steps.length === 0) {
          <p class="muted">No step checkpoints yet.</p>
        } @else {
          <table class="run-steps">
            <thead><tr><th>Step</th><th>Status</th><th>Attempts</th><th>Result</th></tr></thead>
            <tbody>
              @for (step of run()!.steps; track step.stepId) {
                <tr [class.failed-step]="step.status === 'failed' || step.stepId === run()!.failedStepId">
                  <td data-label="Step">{{ step.stepId }}</td>
                  <td data-label="Status"><span class="status" [class]="step.status">{{ step.status }}</span></td>
                  <td data-label="Attempts">{{ step.attempt || 0 }}</td>
                  <td data-label="Result"><pre>{{ step.error || stringify(step.output) }}</pre></td>
                </tr>
              }
            </tbody>
          </table>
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
})
export class RunDetailPage implements OnInit {
  private readonly api = inject(ApiService);
  private readonly route = inject(ActivatedRoute);
  readonly run = signal<RunView | null>(null);
  readonly retries = signal<AuditRow[]>([]);
  readonly loading = signal(true);
  callback = '{\n  "ticket": "cb-9"\n}';

  ngOnInit(): void {
    this.reload();
  }

  reload(): void {
    const id = this.route.snapshot.paramMap.get('id') ?? '';
    this.loading.set(true);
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
}
