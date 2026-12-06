import {DOCUMENT} from '@angular/core';
import {TestBed} from '@angular/core/testing';
import {of} from 'rxjs';
import {GpsPingRequest} from './driver-operations.models';
import {DriverOperationsService} from './driver-operations.service';
import {DriverSimulationService} from './driver-simulation.service';

describe('DriverSimulationService', () => {
  const position = {lat: 22.62, lng: 120.30};
  let response: GpsPingRequest | null;
  let getSimulatedGps: ReturnType<typeof vi.fn>;

  function setup(hostname: string): DriverSimulationService {
    TestBed.configureTestingModule({
      providers: [
        {provide: DOCUMENT, useValue: {location: {hostname}}},
        {provide: DriverOperationsService, useValue: {getSimulatedGps}},
      ],
    });
    return TestBed.inject(DriverSimulationService);
  }

  beforeEach(() => {
    vi.useFakeTimers();
    response = null;
    getSimulatedGps = vi.fn(() => of(response));
  });

  afterEach(() => vi.useRealTimers());

  it('polls and stops with the dashboard subscription, skipping unchanged coordinates', () => {
    const received: (GpsPingRequest | null)[] = [];
    const subscription = setup('localhost').watchPosition().subscribe((point) => received.push(point));

    vi.advanceTimersByTime(0);
    response = position;
    vi.advanceTimersByTime(2_000);
    response = {...position, lng: 120.31};
    vi.advanceTimersByTime(1_000);
    response = null;
    vi.advanceTimersByTime(1_000);
    subscription.unsubscribe();
    vi.advanceTimersByTime(2_000);

    expect(received).toEqual([null, position, {...position, lng: 120.31}, null]);
    expect(getSimulatedGps).toHaveBeenCalledTimes(5);
  });

  it('keeps the production driver site on genuine GPS', () => {
    const subscription = setup('driver.example.com').watchPosition().subscribe();
    vi.advanceTimersByTime(2_000);

    expect(subscription.closed).toBe(true);
    expect(getSimulatedGps).not.toHaveBeenCalled();
  });
});
