import { HttpClient, HttpErrorResponse, HttpHeaders } from '@angular/common/http';
import { Injectable, signal } from '@angular/core';
import { Observable, catchError, throwError } from 'rxjs';

export interface ApiError {
  error?: string;
  code?: string;
  retryable?: boolean;
  details?: unknown;
}

@Injectable({ providedIn: 'root' })
export class ApiService {
  readonly apiKey = signal(sessionStorage.getItem('chainline-key') ?? '');
  readonly lastError = signal('');

  constructor(private readonly http: HttpClient) {}

  setApiKey(value: string): void {
    const key = value.trim();
    this.apiKey.set(key);
    if (key) {
      sessionStorage.setItem('chainline-key', key);
    } else {
      sessionStorage.removeItem('chainline-key');
    }
  }

  get<T>(path: string): Observable<T> {
    return this.http.get<T>(path, { headers: this.headers() }).pipe(catchError((err) => this.fail(err)));
  }

  post<T>(path: string, body: unknown = {}): Observable<T> {
    return this.http.post<T>(path, body, { headers: this.headers() }).pipe(catchError((err) => this.fail(err)));
  }

  put<T>(path: string, body: unknown): Observable<T> {
    return this.http.put<T>(path, body, { headers: this.headers() }).pipe(catchError((err) => this.fail(err)));
  }

  delete<T>(path: string): Observable<T> {
    return this.http.delete<T>(path, { headers: this.headers() }).pipe(catchError((err) => this.fail(err)));
  }

  private headers(): HttpHeaders {
    let headers = new HttpHeaders({ 'Content-Type': 'application/json' });
    const key = this.apiKey();
    if (key) {
      headers = headers.set('Authorization', `Bearer ${key}`);
    }
    return headers;
  }

  private fail(err: HttpErrorResponse): Observable<never> {
    const body = err.error as ApiError | string | null;
    const message =
      typeof body === 'string'
        ? body
        : body?.error || err.message || 'Request failed';
    this.lastError.set(message);
    return throwError(() => new Error(message));
  }
}
