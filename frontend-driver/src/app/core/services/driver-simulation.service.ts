import {DOCUMENT, Injectable, inject} from '@angular/core';
import {EMPTY, Observable, catchError, distinctUntilChanged, exhaustMap, map, of, timeout, timer} from 'rxjs';
import {GpsPingRequest} from './driver-operations.models';
import {DriverOperationsService} from './driver-operations.service';

const LOCAL_HOSTS = new Set(['localhost', '127.0.0.1', '[::1]']);
const SIMULATION_POLL_INTERVAL_MS = 1_000;
const SIMULATION_REQUEST_TIMEOUT_MS = 3_000;

@Injectable({providedIn: 'root'})
export class DriverSimulationService {
  private readonly document = inject(DOCUMENT);
  private readonly operations = inject(DriverOperationsService);

  watchPosition(): Observable<GpsPingRequest | null> {
    if (!LOCAL_HOSTS.has(this.document.location?.hostname ?? '')) return EMPTY;

    return timer(0, SIMULATION_POLL_INTERVAL_MS).pipe(
      exhaustMap(() => this.operations.getSimulatedGps().pipe(
        timeout(SIMULATION_REQUEST_TIMEOUT_MS),
        map((point) => point && Number.isFinite(point.lat) && Number.isFinite(point.lng)
          && Math.abs(point.lat) <= 90 && Math.abs(point.lng) <= 180 ? point : null),
        catchError(() => of(null)),
      )),
      distinctUntilChanged((previous, current) =>
        previous?.lat === current?.lat && previous?.lng === current?.lng,
      ),
    );
  }
}
