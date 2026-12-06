import {TestBed} from '@angular/core/testing';
import {NEVER, of, Subject} from 'rxjs';
import {DriverGpsTrackingService} from './driver-gps-tracking.service';
import {DriverOperationsService} from './driver-operations.service';

describe('司機即時定位', () => {
  let tracking: DriverGpsTrackingService;
  let getCurrentPosition: ReturnType<typeof vi.fn>;
  let uploadGps: ReturnType<typeof vi.fn>;
  const point = {coords: {latitude: 22.62, longitude: 120.28}} as GeolocationPosition;

  beforeEach(() => {
    vi.useFakeTimers();
    getCurrentPosition = vi.fn();
    vi.stubGlobal('navigator', {geolocation: {getCurrentPosition}});
    uploadGps = vi.fn(() => of(undefined));
    TestBed.configureTestingModule({providers: [{provide: DriverOperationsService, useValue: {uploadGps}}]});
    tracking = TestBed.inject(DriverGpsTrackingService);
  });

  afterEach(() => {
    tracking.stop();
    vi.unstubAllGlobals();
    vi.useRealTimers();
  });

  it('上一筆定位或上傳還在進行時，只保留一個請求', () => {
    const upload = new Subject<void>();
    uploadGps.mockReturnValue(upload);
    tracking.start();
    vi.advanceTimersByTime(3_000);
    expect(getCurrentPosition).toHaveBeenCalledTimes(1);
    expect(tracking.lastUploadedAt()).toBeNull();

    getCurrentPosition.mock.calls[0][0](point);
    expect(uploadGps).toHaveBeenCalledWith({lat: 22.62, lng: 120.28});
    vi.advanceTimersByTime(3_000);
    expect(getCurrentPosition).toHaveBeenCalledTimes(1);

    upload.next();
    upload.complete();
    expect(tracking.lastUploadedAt()).not.toBeNull();
    vi.advanceTimersByTime(1_000);
    expect(getCurrentPosition).toHaveBeenCalledTimes(2);
  });

  it('停止追蹤後，較晚回來的定位不會上傳', () => {
    tracking.start();
    vi.advanceTimersByTime(0);
    tracking.stop();
    getCurrentPosition.mock.calls[0][0](point);
    expect(uploadGps).not.toHaveBeenCalled();
  });

  it('定位上傳逾時後會繼續嘗試，成功時清除錯誤', () => {
    uploadGps.mockReturnValueOnce(NEVER);
    tracking.start();
    vi.advanceTimersByTime(0);
    getCurrentPosition.mock.calls[0][0](point);

    vi.advanceTimersByTime(16_000);
    expect(tracking.locationError()).toContain('尚未上傳成功');
    expect(getCurrentPosition).toHaveBeenCalledTimes(2);

    getCurrentPosition.mock.calls[1][0](point);
    expect(tracking.locationError()).toBeNull();
    expect(tracking.lastUploadedAt()).not.toBeNull();
  });
});
