import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { ApiService } from '../api.service';

interface WorkflowView {
  id: string;
  name: string;
  description: string;
  enabled: boolean;
  definition: WorkflowDefinition;
}

interface RetrySettings {
  maxAttempts?: number;
  maxTries?: number;
  tries?: number;
  backoffMs?: number;
  retryGapMs?: number;
  gapMs?: number;
  retryGapSeconds?: number;
  backoffSeconds?: number;
  backoffMultiplier?: number;
}

interface WorkflowDefinition {
  resilience?: RetrySettings;
  steps?: WorkflowStep[];
  [key: string]: unknown;
}

interface WorkflowStep {
  id?: string;
  name?: string;
  type?: string;
  connectionId?: string;
  resilience?: RetrySettings;
  steps?: WorkflowStep[];
  then?: WorkflowStep[];
  else?: WorkflowStep[];
  default?: WorkflowStep[];
  try?: WorkflowStep[];
  catch?: WorkflowStep[];
  finally?: WorkflowStep[];
  cases?: Array<{ steps?: WorkflowStep[] }>;
}

interface StepRow {
  id: string;
  type: string;
  connectionId: string;
  depth: number;
  tries: number | null;
  gapMs: number | null;
}

interface RunRow {
  id: string;
  status: string;
  failedStepId?: string | null;
  error?: string | null;
  startedAt: string;
}

@Component({
  imports: [FormsModule, RouterLink],
  template: `
    <p><a routerLink="/workflows">Back to workflows</a></p>
    @if (loading()) {
      <section class="panel"><p class="muted">Loading workflow.</p></section>
    } @else if (!workflow()) {
      <section class="panel"><p>Workflow not found.</p></section>
    } @else {
      <section class="panel">
        <h2>{{ workflow()!.name }}</h2>
        <p class="muted">{{ workflow()!.description || workflow()!.id }}</p>
      </section>

      <section class="panel stack">
        <h2>Auto retry</h2>
        <p class="muted">A failed connector step is tried this many times, with this gap between tries.</p>
        <label>Number of tries <input type="number" min="1" [(ngModel)]="maxAttempts" name="maxAttempts" /></label>
        <label>Time gap between retries <input type="number" min="0" [(ngModel)]="gapValue" name="gapValue" /></label>
        <label>Gap unit
          <select [(ngModel)]="gapUnit" name="gapUnit">
            <option value="ms">milliseconds</option>
            <option value="seconds">seconds</option>
            <option value="minutes">minutes</option>
          </select>
        </label>
        <button type="button" (click)="saveRetry()">Save retry settings</button>
        @if (retrySaved()) {
          <p>{{ retrySaved() }}</p>
        }
      </section>

      <section class="panel">
        <h2>Orchestration</h2>
        @if (steps().length === 0) {
          <p class="muted">This workflow has no steps.</p>
        } @else {
          <table>
            <thead><tr><th>Step</th><th>Type</th><th>Connection</th><th>Tries</th><th>Retry gap</th></tr></thead>
            <tbody>
              @for (step of steps(); track step.id + step.depth) {
                <tr>
                  <td data-label="Step">{{ indent(step.depth) }}{{ step.id }}</td>
                  <td data-label="Type">{{ step.type }}</td>
                  <td data-label="Connection">{{ step.connectionId || '—' }}</td>
                  <td data-label="Tries">{{ step.tries ?? maxAttempts }}</td>
                  <td data-label="Retry gap">{{ gapLabel(step.gapMs) }}</td>
                </tr>
              }
            </tbody>
          </table>
        }
      </section>

      <section class="panel stack">
        <h2>Validate, dry-run, or start</h2>
        <label>Run input JSON <textarea [(ngModel)]="input" name="input"></textarea></label>
        <label>Idempotency key <input [(ngModel)]="idempotencyKey" name="idempotencyKey" /></label>
        <div class="row">
          <button class="secondary" type="button" (click)="validate()">Validate</button>
          <button class="secondary" type="button" (click)="dryRun()">Dry run</button>
          <button type="button" (click)="start()">Start run</button>
        </div>
        @if (result()) {
          <pre>{{ result() }}</pre>
        }
      </section>

      <section class="panel">
        <h2>Recent runs</h2>
        @if (runs().length === 0) {
          <p class="muted">No runs for this workflow yet.</p>
        } @else {
          <table>
            <thead><tr><th>Run</th><th>Status</th><th>Failed step</th><th>Error</th></tr></thead>
            <tbody>
              @for (run of runs(); track run.id) {
                <tr>
                  <td data-label="Run"><a [routerLink]="['/runs', run.id]">{{ run.id }}</a></td>
                  <td data-label="Status"><span class="status" [class]="run.status">{{ run.status }}</span></td>
                  <td data-label="Failed step">{{ run.failedStepId || '—' }}</td>
                  <td data-label="Error">{{ run.error || '—' }}</td>
                </tr>
              }
            </tbody>
          </table>
        }
      </section>

      <section class="panel">
        <h2>Definition</h2>
        <pre>{{ definitionText() }}</pre>
      </section>
    }
  `,
})
export class WorkflowDetailPage implements OnInit {
  private readonly api = inject(ApiService);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  readonly workflow = signal<WorkflowView | null>(null);
  readonly loading = signal(true);
  readonly result = signal('');
  readonly retrySaved = signal('');
  readonly steps = signal<StepRow[]>([]);
  readonly runs = signal<RunRow[]>([]);
  input = '{\n  "orderId": "1001"\n}';
  idempotencyKey = '';
  maxAttempts = 3;
  gapValue = 400;
  gapUnit: 'ms' | 'seconds' | 'minutes' = 'ms';

  ngOnInit(): void {
    this.reload();
  }

  definitionText(): string {
    return JSON.stringify(this.workflow()?.definition ?? {}, null, 2);
  }

  indent(depth: number): string {
    return depth > 0 ? `${'· '.repeat(depth)}` : '';
  }

  validate(): void {
    const id = this.workflow()?.id;
    if (!id) return;
    this.api.post(`/api/workflows/${id}/validate`, {}).subscribe({
      next: (body) => this.result.set(JSON.stringify(body, null, 2)),
    });
  }

  dryRun(): void {
    const id = this.workflow()?.id;
    if (!id) return;
    this.api.post(`/api/workflows/${id}/dry-run`, { input: JSON.parse(this.input) }).subscribe({
      next: (body) => this.result.set(JSON.stringify(body, null, 2)),
    });
  }

  gapLabel(stepGapMs: number | null): string {
    const gapMs = stepGapMs ?? this.gapMs();
    if (this.gapUnit === 'minutes') return `${gapMs / 60000} min`;
    if (this.gapUnit === 'seconds') return `${gapMs / 1000} s`;
    return `${gapMs} ms`;
  }

  saveRetry(): void {
    const workflow = this.workflow();
    if (!workflow) return;
    const definition = { ...workflow.definition };
    const resilience = { ...(definition.resilience ?? {}) };
    delete resilience.maxTries;
    delete resilience.tries;
    delete resilience.retryGapMs;
    delete resilience.gapMs;
    delete resilience.retryGapSeconds;
    delete resilience.backoffSeconds;
    definition.resilience = {
      ...resilience,
      maxAttempts: Number(this.maxAttempts),
      backoffMs: this.gapMs(),
      backoffMultiplier: 1,
    };
    this.api.put<WorkflowView>(`/api/workflows/${workflow.id}`, {
      id: workflow.id,
      name: workflow.name,
      description: workflow.description,
      enabled: workflow.enabled,
      definition,
    }).subscribe({
      next: (saved) => {
        this.apply(saved);
        this.retrySaved.set('Retry settings saved.');
      },
    });
  }

  start(): void {
    const id = this.workflow()?.id;
    if (!id) return;
    const body: Record<string, unknown> = {
      action: 'start',
      input: JSON.parse(this.input),
    };
    if (this.idempotencyKey.trim()) {
      body['idempotencyKey'] = this.idempotencyKey.trim();
    }
    this.api.post<{ id?: string }>(`/api/workflows/${id}/runs`, body).subscribe({
      next: (run) => {
        if (run.id) {
          void this.router.navigate(['/runs', run.id]);
        } else {
          this.result.set(JSON.stringify(run, null, 2));
        }
      },
    });
  }

  private reload(): void {
    const id = this.route.snapshot.paramMap.get('id') ?? '';
    this.loading.set(true);
    this.api.get<WorkflowView>(`/api/workflows/${id}`).subscribe({
      next: (workflow) => {
        this.apply(workflow);
        this.loading.set(false);
        this.loadRuns(id);
      },
      error: () => this.loading.set(false),
    });
  }

  private apply(workflow: WorkflowView): void {
    this.workflow.set(workflow);
    const resilience = workflow.definition?.resilience ?? {};
    this.maxAttempts = resilience.maxAttempts ?? resilience.maxTries ?? resilience.tries ?? 3;
    this.setGap(gapFrom(resilience) ?? 400);
    this.steps.set(flatten(workflow.definition?.steps ?? [], 0));
  }

  private gapMs(): number {
    const value = Number(this.gapValue) || 0;
    if (this.gapUnit === 'minutes') return Math.round(value * 60000);
    if (this.gapUnit === 'seconds') return Math.round(value * 1000);
    return Math.round(value);
  }

  private setGap(gapMs: number): void {
    if (gapMs > 0 && gapMs % 60000 === 0) {
      this.gapUnit = 'minutes';
      this.gapValue = gapMs / 60000;
    } else if (gapMs > 0 && gapMs % 1000 === 0) {
      this.gapUnit = 'seconds';
      this.gapValue = gapMs / 1000;
    } else {
      this.gapUnit = 'ms';
      this.gapValue = gapMs;
    }
  }

  private loadRuns(workflowId: string): void {
    this.api.get<RunRow[]>(`/api/runs?workflowId=${encodeURIComponent(workflowId)}`).subscribe({
      next: (runs) => this.runs.set(runs),
    });
  }
}

function gapFrom(resilience?: RetrySettings): number | null {
  if (!resilience) return null;
  if (resilience.backoffMs != null) return resilience.backoffMs;
  if (resilience.retryGapMs != null) return resilience.retryGapMs;
  if (resilience.gapMs != null) return resilience.gapMs;
  if (resilience.retryGapSeconds != null) return Math.round(resilience.retryGapSeconds * 1000);
  if (resilience.backoffSeconds != null) return Math.round(resilience.backoffSeconds * 1000);
  return null;
}

function flatten(steps: WorkflowStep[], depth: number): StepRow[] {
  const rows: StepRow[] = [];
  for (const step of steps) {
    rows.push({
      id: step.id || '(missing id)',
      type: step.type || 'step',
      connectionId: step.connectionId || '',
      depth,
      tries: step.resilience?.maxAttempts ?? step.resilience?.maxTries ?? step.resilience?.tries ?? null,
      gapMs: gapFrom(step.resilience),
    });
    for (const nested of [step.steps, step.then, step.else, step.default, step.try, step.catch, step.finally]) {
      if (nested?.length) rows.push(...flatten(nested, depth + 1));
    }
    for (const branch of step.cases ?? []) {
      if (branch.steps?.length) rows.push(...flatten(branch.steps, depth + 1));
    }
  }
  return rows;
}
