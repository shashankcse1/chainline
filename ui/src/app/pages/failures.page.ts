import { Component, OnInit, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { ApiService } from '../api.service';

interface ReasonRow {
  reason: string;
  failedStepId: string;
  workflowId: string;
  count: number;
  runIds: string[];
}

interface DayRow {
  date: string;
  failures: number;
  reasons: ReasonRow[];
}

interface Dashboard {
  zone: string;
  days: number;
  from: string;
  to: string;
  failures: number;
  reasons: ReasonRow[];
  daily: DayRow[];
}

@Component({
  imports: [FormsModule, RouterLink],
  template: `
    <section class="panel">
      <div class="row" style="justify-content: space-between">
        <h2>Daily failures</h2>
        <label class="days">
          Days
          <select [(ngModel)]="days" name="days" (ngModelChange)="reload()">
            <option [ngValue]="7">7</option>
            <option [ngValue]="14">14</option>
            <option [ngValue]="30">30</option>
          </select>
        </label>
      </div>
      @if (loading()) {
        <p class="muted">Loading daily failures.</p>
      } @else if (loadError()) {
        <p>{{ loadError() }}</p>
      } @else if (dashboard(); as data) {
        <div class="grid">
          <div class="stat"><span class="muted">Failures</span><strong>{{ data.failures }}</strong></div>
          <div class="stat"><span class="muted">Days with failures</span><strong>{{ daysWithFailures(data) }}</strong></div>
          <div class="stat"><span class="muted">Reasons</span><strong>{{ data.reasons.length }}</strong></div>
          <div class="stat"><span class="muted">Time zone</span><strong class="zone">{{ data.zone }}</strong></div>
        </div>
        <p class="muted">Counts use the failure time from {{ data.from }} through {{ data.to }}.</p>
      }
    </section>

    @if (!loading() && !loadError() && dashboard(); as data) {
      <section class="panel">
        <h2>Failures by day</h2>
        @if (data.failures === 0) {
          <p class="muted">No failed runs in this window.</p>
        } @else {
          <div class="bars">
            @for (day of data.daily; track day.date) {
              <div class="bar-row">
                <span class="bar-date">{{ day.date }}</span>
                <div class="bar-track">
                  <div class="bar-fill" [style.width.%]="barWidth(day.failures, data)"></div>
                </div>
                <strong>{{ day.failures }}</strong>
              </div>
            }
          </div>
        }
      </section>

      <section class="panel">
        <h2>Failure reasons</h2>
        @if (data.reasons.length === 0) {
          <p class="muted">No failure reasons in this window.</p>
        } @else {
          <table>
            <thead><tr><th>Reason</th><th>Failed step</th><th>Workflow</th><th>Count</th><th>Runs</th></tr></thead>
            <tbody>
              @for (reason of data.reasons; track reason.workflowId + reason.failedStepId + reason.reason) {
                <tr>
                  <td data-label="Reason">{{ reason.reason }}</td>
                  <td data-label="Failed step">{{ reason.failedStepId }}</td>
                  <td data-label="Workflow"><a [routerLink]="['/workflows', reason.workflowId]">{{ reason.workflowId }}</a></td>
                  <td data-label="Count">{{ reason.count }}</td>
                  <td data-label="Runs">
                    @for (runId of reason.runIds; track runId) {
                      <a [routerLink]="['/runs', runId]">{{ runId }}</a>
                    }
                  </td>
                </tr>
              }
            </tbody>
          </table>
        }
      </section>

      <section class="panel">
        <h2>Reasons by day</h2>
        @if (data.failures === 0) {
          <p class="muted">Daily reasons appear after a run fails.</p>
        } @else {
          @for (day of daysNewestFirst(data); track day.date) {
            @if (day.failures > 0) {
              <h3>{{ day.date }} · {{ day.failures }}</h3>
              <table>
                <thead><tr><th>Reason</th><th>Failed step</th><th>Workflow</th><th>Count</th></tr></thead>
                <tbody>
                  @for (reason of day.reasons; track reason.workflowId + reason.failedStepId + reason.reason) {
                    <tr>
                      <td data-label="Reason">{{ reason.reason }}</td>
                      <td data-label="Failed step">{{ reason.failedStepId }}</td>
                      <td data-label="Workflow">{{ reason.workflowId }}</td>
                      <td data-label="Count">{{ reason.count }}</td>
                    </tr>
                  }
                </tbody>
              </table>
            }
          }
        }
      </section>
    }
  `,
  styles: [`
    .days { display: grid; gap: 4px; min-width: 88px; }
    .zone { font-size: 18px; }
    .bars { display: grid; gap: 8px; }
    .bar-row { display: grid; grid-template-columns: 110px 1fr 36px; gap: 8px; align-items: center; }
    .bar-track { background: #f4efe6; border-radius: 999px; height: 12px; overflow: hidden; }
    .bar-fill { background: #9f2d2d; height: 100%; }
    h3 { margin: 16px 0 8px; font-size: 15px; }
    td a { display: inline-block; margin: 0 8px 4px 0; }
    @media (max-width: 720px) {
      .bar-row { grid-template-columns: 1fr; }
    }
  `],
})
export class FailuresPage implements OnInit {
  private readonly api = inject(ApiService);
  readonly loading = signal(true);
  readonly loadError = signal('');
  readonly dashboard = signal<Dashboard | null>(null);
  days = 14;

  ngOnInit(): void {
    this.reload();
  }

  reload(): void {
    this.loading.set(true);
    this.loadError.set('');
    const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
    this.api.get<Dashboard>(`/api/dashboard/daily-failures?days=${this.days}&zone=${encodeURIComponent(zone)}`).subscribe({
      next: (body) => {
        this.dashboard.set(body);
        this.loading.set(false);
      },
      error: (err: Error) => {
        this.loadError.set(err.message);
        this.loading.set(false);
      },
    });
  }

  daysWithFailures(data: Dashboard): number {
    return data.daily.filter((day) => day.failures > 0).length;
  }

  daysNewestFirst(data: Dashboard): DayRow[] {
    return [...data.daily].reverse();
  }

  barWidth(count: number, data: Dashboard): number {
    const max = Math.max(1, ...data.daily.map((day) => day.failures));
    return Math.round((count / max) * 100);
  }
}
