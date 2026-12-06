import { Injectable, inject, signal } from '@angular/core';
import { catchError, EMPTY, exhaustMap, Observable, Subscription, switchMap, tap, timeout, timer } from 'rxjs';
import { DriverOperationsService } from './driver-operations.service';

const GPS_UPLOAD_INTERVAL_MS = 1_000;
const GPS_REQUEST_TIMEOUT_MS = 15_000;

@Injectable({ providedIn: 'root' })
export class DriverGpsTrackingService {
  readonly isTracking = signal(false);
  readonly lastUploadedAt = signal<Date | null>(null);
  readonly locationError = signal<string | null>(null);

  private readonly operations = inject(DriverOperationsService);
  private tracking: Subscription | null = null;

  start(): void {
    if (this.tracking) {
      return;
    }

    this.isTracking.set(true);
    this.lastUploadedAt.set(null);
    this.locationError.set(null);
    this.tracking = timer(0, GPS_UPLOAD_INTERVAL_MS).pipe(
      exhaustMap(() => this.getPosition().pipe(
        catchError((error: Error) => {
          this.locationError.set(error.message);
          return EMPTY;
        }),
        switchMap(({coords}) => this.operations.uploadGps({lat: coords.latitude, lng: coords.longitude}).pipe(
          timeout(GPS_REQUEST_TIMEOUT_MS),
          tap(() => {
            this.lastUploadedAt.set(new Date());
            this.locationError.set(null);
          }),
          catchError(() => {
            this.locationError.set('定位尚未上傳成功，將於下一輪自動再試。');
            return EMPTY;
          }),
        )),
      )),
    ).subscribe();
  }

  stop(): void {
    this.tracking?.unsubscribe();
    this.tracking = null;
    this.isTracking.set(false);
  }

  private getPosition(): Observable<GeolocationPosition> {
    return new Observable(subscriber => {
      if (typeof navigator === 'undefined' || !navigator.geolocation) {
        subscriber.error(new Error('此裝置無法取得定位資訊。'));
        return;
      }

      navigator.geolocation.getCurrentPosition(
        (position) => {
          subscriber.next(position);
          subscriber.complete();
        },
        (error) => subscriber.error(new Error(error.code === error.PERMISSION_DENIED
          ? '請允許瀏覽器存取定位，才能回報目前位置。'
          : '暫時無法取得定位，將於下一輪再試。')),
        {enableHighAccuracy: true, timeout: GPS_REQUEST_TIMEOUT_MS, maximumAge: 0},
      );
    });
  }
}
