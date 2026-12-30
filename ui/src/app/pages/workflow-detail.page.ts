import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { ApiService } from '../api.service';

interface WorkflowView {
  id: string;
  name: string;
  description: string;
  enabled: boolean;
  definition: unknown;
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
        <pre>{{ definitionText() }}</pre>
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
  input = '{\n  "orderId": "1001"\n}';
  idempotencyKey = '';

  ngOnInit(): void {
    const id = this.route.snapshot.paramMap.get('id') ?? '';
    this.api.get<WorkflowView>(`/api/workflows/${id}`).subscribe({
      next: (workflow) => {
        this.workflow.set(workflow);
        this.loading.set(false);
      },
      error: () => this.loading.set(false),
    });
  }

  definitionText(): string {
    return JSON.stringify(this.workflow()?.definition ?? {}, null, 2);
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
}
