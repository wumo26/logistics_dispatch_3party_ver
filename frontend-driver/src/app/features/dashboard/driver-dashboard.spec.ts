import {HttpErrorResponse} from '@angular/common/http';
import {signal, WritableSignal} from '@angular/core';
import {TestBed} from '@angular/core/testing';
import {MatBottomSheet} from '@angular/material/bottom-sheet';
import {Router} from '@angular/router';
import {EMPTY, NEVER, Observable, of, Subject, throwError} from 'rxjs';
import {DriverAuthService} from '../../core/auth/driver-auth.service';
import {DriverChatSocketService} from '../../core/services/driver-chat-socket.service';
import {DriverGpsTrackingService} from '../../core/services/driver-gps-tracking.service';
import {AttendanceRecordDto, DriverRouteTask, DriverTasksResponse, GpsPingRequest, MileageLogResponse} from '../../core/services/driver-operations.models';
import {DriverOperationsService} from '../../core/services/driver-operations.service';
import {DriverWeatherService} from '../../core/services/driver-weather.service';
import {DriverDashboard, findNearestRouteSegment} from './driver-dashboard';

describe('findNearestRouteSegment', () => {
  // 台南往北的三個點，間隔約 3 公里
  const route = [
    [120.2255, 22.9908] as [number, number],
    [120.2578, 23.0264] as [number, number],
    [120.2954, 23.0781] as [number, number],
  ];

  it('車輛位於長路段中間時仍能判定沿著道路行駛', () => {
    const midpoint: [number, number] = [
      (route[1][0] + route[2][0]) / 2,
      (route[1][1] + route[2][1]) / 2,
    ];
    const result = findNearestRouteSegment(midpoint, route);

    expect(result?.index).toBe(1);
    expect(result?.distance).toBeLessThan(1);
  });

  it('偏離路線時回報實際距離', () => {
    // 往東偏 0.1 度，約 10 公里
    const result = findNearestRouteSegment([120.3578, 23.0264], route);

    expect(result?.distance).toBeGreaterThan(5000);
  });

  it('在起點附近時索引是 0', () => {
    const result = findNearestRouteSegment([120.2256, 22.9910], route);

    expect(result?.index).toBe(0);
  });

  it('沒有可用的線段時回傳空值', () => {
    expect(findNearestRouteSegment([120.22, 22.99], [])).toBeNull();
    expect(findNearestRouteSegment([120.22, 22.99], [[120.22, 22.99], [120.22, 22.99]])).toBeNull();
  });
});

describe('司機行駛中的導航線', () => {
  it('接近終點仍顯示最後一段道路，剩餘距離從司機所在位置計算', () => {
    const route: [number, number][] = [[120, 23], [120.001, 23], [120.002, 23]];
    const renderLine = vi.fn();
    const dashboard = Object.assign(Object.create(DriverDashboard.prototype), {
      routeLatLng: route,
      routeDistanceScale: 1,
      routeDurationSecondsPerMeter: 1,
      navigationDistanceMeters: signal<number | null>(250),
      navigationDurationSeconds: signal<number | null>(250),
      offRouteStreak: 0,
      showMapLocation: () => renderLine(dashboard.routeLatLng),
    });

    dashboard.applyNavigationPosition([120.0018, 23], null);

    expect(renderLine).toHaveBeenCalledWith(route.slice(1));
    expect(dashboard.navigationDistanceMeters()).toBeGreaterThan(0);
    expect(dashboard.navigationDistanceMeters()).toBeLessThan(25);
  });

  it('連續模擬偏移不會另啟用真實 GPS 的連續偏離判定', () => {
    const route: [number, number][] = [[120, 23], [120.001, 23]];
    const dashboard = Object.assign(Object.create(DriverDashboard.prototype), {
      routeLatLng: route, offRouteStreak: 0, lastRecalcAt: 0,
      showMapLocation: vi.fn(), fetchRoute: vi.fn(),
    });
    for (let i = 0; i < 3; i++) {
      dashboard.applyNavigationPosition([120.002, 23.004 + i / 1000], null, true);
    }
    expect(dashboard.offRouteStreak).toBe(0);
    expect(dashboard.fetchRoute).not.toHaveBeenCalled();
  });
});

describe('導航地圖保持市區視角', () => {
  type Point = [number, number];
  const taipei: Point = [121.5654, 25.033];
  const kaohsiung: Point = [120.3014, 22.6273];
  const localRoute: Point[] = [[120.294, 22.6273], [120.299, 22.6273], kaohsiung];

  function render(
    origin: Point | null,
    hasRoute: boolean,
    {isNavigating = false, route: routeOverride, hasLiveMapLocation = origin !== null}:
      {isNavigating?: boolean; route?: Point[]; hasLiveMapLocation?: boolean} = {},
  ) {
    const map = {
      easeTo: vi.fn(), flyTo: vi.fn(), fitBounds: vi.fn(),
      getZoom: () => 7,
    };
    const setNavigationRoute = vi.fn();
    class Popup {
      setLngLat() { return this; }
      setText() { return this; }
      addTo() { return this; }
      remove() { return this; }
    }
    const route = routeOverride ?? (hasRoute ? [origin ?? taipei, kaohsiung] : []);
    const dashboard = Object.assign(Object.create(DriverDashboard.prototype), {
      maplibre: {Popup}, driverMap: map, driverMapReady: true,
      currentMapLocation: origin, hasLiveMapLocation, destinationMarker: {setLngLat: vi.fn()},
      destinationLocation: () => kaohsiung, destinationName: () => '測試門市',
      isNavigating: signal(isNavigating), routeLatLng: route, setNavigationRoute, lastMovementHeading: 120,
      isNearNavigationDestination: signal(false),
      navigationRouteState: signal('ready'), canNavigateToSelectedDestination: () => true,
      isAttendanceSheetExpanded: signal(false), attendanceSheetDragOffset: signal(0),
      requestWakeLock: vi.fn(), releaseWakeLock: vi.fn(),
    });

    dashboard.renderNavigationMap(false);
    return {dashboard, map, route, setNavigationRoute};
  }

  it.each([false, true])('跨城市時維持司機所在市區（路線已取得：%s）', (hasRoute) => {
    const {map, setNavigationRoute} = render(taipei, hasRoute);

    expect(map.easeTo).toHaveBeenCalledWith({center: taipei, zoom: 15, bearing: 0, duration: 0});
    expect(map.flyTo).not.toHaveBeenCalled();
    expect(map.fitBounds).not.toHaveBeenCalled();
    expect(setNavigationRoute).toHaveBeenCalledWith([]);
  });

  it('鄰近門市也保持司機位置的市區視角', () => {
    const origin: [number, number] = [120.2861, 22.6523];
    const {map} = render(origin, true);

    expect(map.easeTo).toHaveBeenCalledWith({center: origin, zoom: 15, bearing: 0, duration: 0});
    expect(map.fitBounds).not.toHaveBeenCalled();
  });

  it('沒有司機位置時顯示目的地周圍', () => {
    const {map} = render(null, false);
    expect(map.easeTo).toHaveBeenCalledWith({center: kaohsiung, zoom: 15, bearing: 0, duration: 0});
  });

  it('導航中接著用更近的街道視角跟隨司機車頭', () => {
    const {map} = render(taipei, true, {isNavigating: true});
    expect(map.easeTo).toHaveBeenCalledWith({center: taipei, zoom: 16, bearing: 120, duration: 0});
  });

  it('開始導航後只畫沿道路投影後剩餘的路線', () => {
    const origin: Point = [120.3, 22.6273];
    const {dashboard, setNavigationRoute} = render(origin, true, {isNavigating: true, route: localRoute});

    const displayedRoute: Point[] = setNavigationRoute.mock.lastCall?.[0];
    expect(displayedRoute).toHaveLength(2);
    expect(displayedRoute[0][0]).toBeCloseTo(origin[0], 8);
    expect(displayedRoute[0][1]).toBeCloseTo(origin[1], 8);
    expect(displayedRoute[1]).toEqual(kaohsiung);
    expect(dashboard.routeLatLng).toEqual(localRoute);
    expect(dashboard.isNearNavigationDestination()).toBe(false);
  });

  it('預先取得的路線等司機按開始才畫，結束導航後定位更新也不會重畫', () => {
    const {dashboard, setNavigationRoute} = render(localRoute[0], true, {route: localRoute});
    expect(setNavigationRoute.mock.lastCall?.[0]).toEqual([]);

    dashboard.startNavigation();
    expect(setNavigationRoute.mock.lastCall?.[0]).toEqual(localRoute);

    dashboard.stopNavigation();
    expect(setNavigationRoute.mock.lastCall?.[0]).toEqual([]);
    dashboard.currentMapLocation = localRoute[1];
    dashboard.renderNavigationMap(false);
    expect(setNavigationRoute.mock.lastCall?.[0]).toEqual([]);
    expect(dashboard.routeLatLng).toEqual(localRoute);
  });

  it('目的地消失時清除地圖上上一站的線', () => {
    const {dashboard, setNavigationRoute} = render(localRoute[0], true, {isNavigating: true, route: localRoute});
    dashboard.destinationMarker.remove = vi.fn();
    dashboard.destinationLocation = () => null;

    dashboard.renderNavigationMap(false);

    expect(setNavigationRoute.mock.lastCall?.[0]).toEqual([]);
    expect(dashboard.destinationMarker).toBeNull();
  });

  it.each([0, 0.0001])('抵達或在門市附近時隱藏導航線（經度差：%s）', (offset) => {
    const origin: Point = [kaohsiung[0] - offset, kaohsiung[1]];
    const {dashboard, map, setNavigationRoute} = render(origin, true, {isNavigating: true, route: localRoute});

    expect(dashboard.isNearNavigationDestination()).toBe(true);
    expect(setNavigationRoute).toHaveBeenCalledWith([]);
    expect(dashboard.routeLatLng).toEqual(localRoute);
    expect(map.easeTo).toHaveBeenCalledWith({center: origin, zoom: 16, bearing: 120, duration: 0});
  });

  it('使用上次定位顯示地圖時不判定為已到門市附近', () => {
    const {dashboard} = render(kaohsiung, true, {route: localRoute, hasLiveMapLocation: false});

    expect(dashboard.isNearNavigationDestination()).toBe(false);
  });
});

describe('模擬定位重新規劃', () => {
  const road = [[120.28, 22.65], [120.29, 22.65]];

  it('拖離道路時從新的位置規劃，進行中的請求只保留一筆', () => {
    const state = signal<'ready' | 'loading'>('ready');
    const fetchRoute = vi.fn(() => state.set('loading'));
    const dashboard = Object.assign(Object.create(DriverDashboard.prototype), {
      activeTab: () => 'map', isNavigating: () => false, navigationRouteState: state,
      routeLatLng: road, fetchRoute,
    });

    dashboard.replanFromSimulatedPosition([120.285, 22.6501]);
    expect(fetchRoute).not.toHaveBeenCalled();
    dashboard.replanFromSimulatedPosition([120.29, 22.654]);
    dashboard.replanFromSimulatedPosition([120.291, 22.655]);
    expect(fetchRoute).toHaveBeenCalledOnce();
    expect(dashboard.routeLatLng).toBe(road);
  });

  it('重算暫時失敗會保留目前路線，權限錯誤會清除路線', () => {
    const dashboard = Object.assign(Object.create(DriverDashboard.prototype), {
      clearNavigationRoute: vi.fn(), renderNavigationMap: vi.fn(),
      navigationRouteState: signal('ready'), navigationRouteError: signal(null),
    });
    dashboard.showRouteError('連線中斷', false, true);
    expect(dashboard.clearNavigationRoute).not.toHaveBeenCalled();
    expect(dashboard.navigationRouteState()).toBe('error');
    dashboard.showRouteError('檢查尚未通過', false);
    expect(dashboard.clearNavigationRoute).toHaveBeenCalledOnce();
  });
});

describe('今日任務更新', () => {
  afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

  it('重新讀取同一天的發布結果，檢查通過後才開放導航', () => {
    vi.useFakeTimers();
    const initial: DriverTasksResponse = {date: '2026-12-06', driverId: 1, driverName: '測試司機', routes: []};
    const getTodayTasks = vi.fn(() => of(initial));
    const gpsRoute = vi.fn(() => EMPTY);
    vi.spyOn(DriverDashboard.prototype, 'ngAfterViewInit').mockImplementation(() => {});
    TestBed.configureTestingModule({
      imports: [DriverDashboard],
      providers: [
        {provide: DriverAuthService, useValue: {user: signal(null)}},
        {provide: DriverOperationsService, useValue: {
          getTodayTasks, getTodayAttendance: () => EMPTY, getPublishedShifts: () => EMPTY,
          getProfile: () => EMPTY, getLeaveRequests: () => of([]), getTodayMileage: () => of(null), gpsRoute,
        }},
        {provide: DriverWeatherService, useValue: {getCurrentWeather: () => EMPTY}},
        {provide: DriverGpsTrackingService, useValue: {stop: vi.fn()}},
        {provide: DriverChatSocketService, useValue: {pushes$: EMPTY, connected$: EMPTY, connect: vi.fn(), disconnect: vi.fn()}},
        {provide: Router, useValue: {}},
        {provide: MatBottomSheet, useValue: {}},
      ],
    }).overrideComponent(DriverDashboard, {set: {template: `
      <button class="tasks" (click)="setActiveTab('tasks')">任務</button>
      <p>{{ visibleTaskViewState() }}</p>
      @for (route of todayTasks()?.routes ?? []; track route.routeId) {
        @for (stop of route.stops; track stop.orderId) {
          <button class="navigate" [disabled]="!canNavigate(route, stop)"
            (click)="selectTaskForNavigation(route, stop)">導航</button>
        }
        <button class="inspection" (click)="setInspectionReady(route, true)">檢查通過</button>
      }
      <span class="navigation-state">{{ activeTab() }}</span>
    `}});
    const fixture = TestBed.createComponent(DriverDashboard);
    try {
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('p').textContent).toBe('empty');
      const task: DriverRouteTask = {
        routeId: 4, status: 'PUBLISHED', preTripPassed: false,
        warehouse: {id: 3, warehouseCode: 'WH', name: '物流站', address: '', lat: null, lng: null, phone: null},
        vehicle: {id: 1, plateNumber: 'TEST', vehicleType: '貨車', capacity: 3}, totalDistance: null,
        estimatedFuelCost: null, estimatedWorkMinutes: null, loadRate: null, stopCount: 1, totalBoxes: 1,
        stops: [{
          sequence: 1, orderId: 7, orderNumber: 'ORDER-7', orderStatus: 'CONFIRMED', expectedBoxCount: 1,
          itemDescription: null, orderNotes: null, loadedAt: null, loadingRequired: false, itemChecklistCompleted: false,
          items: [], storeId: 4, storeCode: 'STORE-4', storeName: '門市', address: '', lat: 22.62, lng: 120.30,
          contactName: null, phone: null, receivingStart: null, receivingEnd: null,
        }],
      };
      getTodayTasks.mockReturnValue(of({...initial, routes: [task]}));
      fixture.nativeElement.querySelector('.tasks').click();
      fixture.detectChanges();
      expect(getTodayTasks).toHaveBeenCalledTimes(2);
      expect(fixture.nativeElement.querySelector('p').textContent).toBe('ready');
      const navigation = fixture.nativeElement.querySelector('.navigate') as HTMLButtonElement;
      expect(navigation.disabled).toBe(true);
      navigation.click();
      expect(fixture.nativeElement.querySelector('.navigation-state').textContent).toBe('tasks');
      expect(gpsRoute).not.toHaveBeenCalled();

      fixture.nativeElement.querySelector('.inspection').click();
      fixture.detectChanges();
      expect(navigation.disabled).toBe(false);

      getTodayTasks.mockReturnValue(of(initial));
      vi.advanceTimersByTime(60_000);
      fixture.detectChanges();
      expect(getTodayTasks).toHaveBeenCalledTimes(3);
      expect(fixture.nativeElement.querySelector('p').textContent).toBe('empty');
    } finally {
      fixture.destroy();
    }
  });
});

describe('返回出發倉庫', () => {
  it('末站交付後立即規劃回倉，等司機開始導航，收車後清除路線', () => {
    const destination = {
      routeId: 4,
      warehouse: {id: 3, warehouseCode: 'WH', name: '物流站', address: '', lat: 22.64, lng: 120.30, phone: null},
    };
    const empty: DriverTasksResponse = {date: '2026-12-06', driverId: 1, driverName: '測試司機', routes: []};
    const routes: DriverRouteTask[] = [{
      routeId: 4, status: 'PUBLISHED', preTripPassed: true, warehouse: destination.warehouse,
      vehicle: {id: 1, plateNumber: 'TEST', vehicleType: '貨車', capacity: 3}, totalDistance: null,
      estimatedFuelCost: null, estimatedWorkMinutes: null, loadRate: null, stopCount: 1, totalBoxes: 1,
      stops: [{
        sequence: 1, orderId: 7, orderNumber: 'ORDER-7', orderStatus: 'IN_DELIVERY', expectedBoxCount: 1,
        itemDescription: null, orderNotes: null, loadedAt: null, loadingRequired: false, itemChecklistCompleted: false,
        items: [], storeId: 4, storeCode: 'STORE-4', storeName: '門市', address: '', lat: 22.62, lng: 120.30,
        contactName: null, phone: null, receivingStart: null, receivingEnd: null,
      }],
    }];
    const getTodayTasks = vi.fn(() => of({...empty, returnToWarehouse: destination} as DriverTasksResponse));
    const returnRoute = vi.fn(() => of({path: [[22.62, 120.30], [22.64, 120.30]], distance: 2300, duration: 480}));
    const dashboard = Object.assign(Object.create(DriverDashboard.prototype), {
      operations: {
        getTodayTasks, returnRoute, gpsRoute: vi.fn(),
        endMileage: () => of({date: empty.date, endTime: '2026-12-06T18:00:00'}),
      },
      todayTasks: signal<DriverTasksResponse>({...empty, routes}), currentTaskDate: () => empty.date,
      attendance: signal<AttendanceRecordDto | null>(null),
      taskViewState: signal('ready'), taskError: signal(null), activeTab: () => 'map',
      taskActionError: signal(null), taskActionMessage: signal(null), isTaskSubmitting: signal(false),
      navigationSelection: signal({task: {route: routes[0], stop: routes[0].stops[0]}, returnToWarehouse: null}),
      selectedTask: () => dashboard.navigationSelection().task,
      returnToWarehouse: () => dashboard.navigationSelection().returnToWarehouse,
      navigationRouteError: signal(null), navigationRouteState: signal('ready'),
      navigationDistanceMeters: signal(null), navigationDurationSeconds: signal(null),
      isNavigating: signal(true), currentMapLocation: [120.30, 22.62], hasLiveMapLocation: true,
      isAttendanceSheetExpanded: signal(false), attendanceSheetDragOffset: signal(0),
      canRecordMileage: () => true, todayMileage: signal({startTime: '2026-12-06T08:00:00', endTime: null}),
      isMileageSubmitting: signal(false), mileageMessage: signal(null),
      mileageError: signal(null), simulatedLocation: () => null, renderNavigationMap: vi.fn(), setNavigationRoute: vi.fn(),
      uploadSelectedDeliveryPhoto: () => of(undefined), closeDeliveryAction: vi.fn(), requestWakeLock: vi.fn(),
    });

    dashboard.submitDeliveryResult(() => of({orderId: 7, orderStatus: 'COMPLETED'}), '已交貨');

    expect(getTodayTasks).toHaveBeenCalledOnce();
    expect(dashboard.selectedTask()).toBeNull();
    expect(dashboard.returnToWarehouse()).toEqual(destination);
    expect(dashboard.destinationName()).toBe('物流站');
    expect(dashboard.isAttendanceSheetExpanded()).toBe(true);
    expect(returnRoute).toHaveBeenCalledWith({lat: 22.62, lng: 120.30});
    expect(dashboard.routeLatLng).toEqual([[120.30, 22.62], [120.30, 22.64]]);
    expect(dashboard.isNavigating()).toBe(false);

    dashboard.startNavigation();
    dashboard.loadTodayTasks();
    expect(dashboard.isNavigating()).toBe(true);
    expect(returnRoute).toHaveBeenCalledOnce();

    getTodayTasks.mockReturnValue(of(empty));
    dashboard.submitEndMileage();
    expect(dashboard.returnToWarehouse()).toBeNull();
    expect(dashboard.routeLatLng).toEqual([]);
    expect(dashboard.isNavigating()).toBe(false);
  });
});

describe('出勤查詢中斷後的定位回報', () => {
  const date = '2026-12-06';
  const working: AttendanceRecordDto = {
    id: 1, driverShiftId: 1, driverId: 1, workDate: date, clockInAt: `${date}T08:00:00`, clockOutAt: null,
    breakUsed: false, breakStartedAt: null, breakEndsAt: null, remainingBreakSeconds: 0,
    status: 'WORKING', gpsAllowed: true,
  };
  const clockedOut: AttendanceRecordDto = {
    ...working, clockOutAt: `${date}T17:00:00`, status: 'CLOCKED_OUT', gpsAllowed: false,
  };
  const onBreak: AttendanceRecordDto = {
    ...working, status: 'ON_BREAK', gpsAllowed: false, breakUsed: true, remainingBreakSeconds: 3_370,
  };

  afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

  function setup(
    initial: Observable<AttendanceRecordDto> = of(working),
    tasks: Observable<DriverTasksResponse> = EMPTY,
  ) {
    vi.useFakeTimers();
    const getAttendance = vi.fn(() => initial);
    const clockOut = vi.fn(() => of(clockedOut));
    const gps = {start: vi.fn(), stop: vi.fn()};
    vi.spyOn(DriverDashboard.prototype, 'ngAfterViewInit').mockImplementation(() => {});
    TestBed.configureTestingModule({
      imports: [DriverDashboard],
      providers: [
        {provide: DriverAuthService, useValue: {user: signal(null)}},
        {provide: DriverOperationsService, useValue: {
          getTodayAttendance: getAttendance, clockOut, getTodayMileage: () => of(null),
          getTodayTasks: () => tasks, getPublishedShifts: () => EMPTY, getProfile: () => EMPTY,
          getLeaveRequests: () => of([]),
        }},
        {provide: DriverWeatherService, useValue: {getCurrentWeather: () => EMPTY}},
        {provide: DriverGpsTrackingService, useValue: gps},
        {provide: DriverChatSocketService, useValue: {pushes$: EMPTY, connected$: EMPTY, connect: vi.fn(), disconnect: vi.fn()}},
        {provide: Router, useValue: {}},
        {provide: MatBottomSheet, useValue: {}},
      ],
    }).overrideComponent(DriverDashboard, {set: {template: `
      <p>{{ attendanceViewState() }} {{ attendance()?.status }}</p>
      <button (click)="clockOut()">下班打卡</button>
      @if (attendanceActionError(); as actionError) { <p role="alert">{{ actionError }}</p> }
      @if (returnToWarehouse()) { <p class="depot-hint">{{ nearDestinationMessage() }}</p> }
      @if (attendance()?.status === 'ON_BREAK') { <p class="break-status">{{ formatBreakCountdown() }}</p> }
    `}});
    const fixture = TestBed.createComponent(DriverDashboard);
    return {fixture, getAttendance, clockOut, gps};
  }

  it('下班打卡失敗時顯示原因，出勤自動刷新後仍保留', () => {
    const {fixture, getAttendance, clockOut} = setup();
    try {
      clockOut.mockReturnValueOnce(throwError(() => new HttpErrorResponse({
        status: 400, error: {message: '請先按收車，再下班打卡。'},
      })));
      fixture.detectChanges();
      (fixture.nativeElement.querySelector('button') as HTMLButtonElement).click();
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('[role="alert"]').textContent).toContain('請先按收車');

      vi.advanceTimersByTime(5_000);
      fixture.detectChanges();
      expect(getAttendance).toHaveBeenCalledTimes(2);
      expect(fixture.nativeElement.querySelector('[role="alert"]').textContent).toContain('請先按收車');
    } finally {
      fixture.destroy();
    }
  });

  it('未登記出車的回倉提示指向下班打卡，成功後任務刷新也不再顯示回倉', () => {
    const tasks = of({
      date, driverId: 1, driverName: '測試司機', routes: [],
      returnToWarehouse: {
        routeId: 4,
        warehouse: {id: 3, warehouseCode: 'WH', name: '物流站', address: '', lat: 22.64, lng: 120.30, phone: null},
      },
    });
    const {fixture} = setup(of(working), tasks);
    try {
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('.depot-hint').textContent).toContain('可下班打卡');

      (fixture.nativeElement.querySelector('button') as HTMLButtonElement).click();
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('.depot-hint')).toBeNull();

      vi.advanceTimersByTime(60_000);
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('.depot-hint')).toBeNull();
    } finally {
      fixture.destroy();
    }
  });

  it('上班後查詢暫時失敗會保留回報並連續重試，確認下班後才停止', () => {
    const {fixture, getAttendance, gps} = setup();
    try {
      expect(gps.start).toHaveBeenCalledOnce();
      getAttendance
        .mockReturnValueOnce(throwError(() => new HttpErrorResponse({status: 503})))
        .mockReturnValueOnce(throwError(() => new HttpErrorResponse({status: 0})))
        .mockReturnValueOnce(of(working))
        .mockReturnValue(of(clockedOut));

      vi.advanceTimersByTime(65_000);
      fixture.detectChanges();
      expect(getAttendance).toHaveBeenCalledTimes(3);
      expect(fixture.nativeElement.querySelector('p').textContent).toContain('ready WORKING');
      expect(gps.stop).not.toHaveBeenCalled();

      vi.advanceTimersByTime(65_000);
      fixture.detectChanges();
      expect(gps.start).toHaveBeenCalledTimes(2);
      expect(gps.stop).toHaveBeenCalledOnce();
      expect(fixture.nativeElement.querySelector('p').textContent).toContain('CLOCKED_OUT');
      vi.advanceTimersByTime(65_000);
      expect(getAttendance).toHaveBeenCalledTimes(5);
    } finally {
      fixture.destroy();
    }
  });

  it('首次查詢逾時會重試，只有確認上班才開始回報', () => {
    const {fixture, getAttendance, gps} = setup(NEVER);
    try {
      getAttendance.mockReturnValue(of(working));
      vi.advanceTimersByTime(15_000);
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('p').textContent).toContain('error');
      expect(gps.start).not.toHaveBeenCalled();

      vi.advanceTimersByTime(5_000);
      fixture.detectChanges();
      expect(getAttendance).toHaveBeenCalledTimes(2);
      expect(gps.start).toHaveBeenCalledOnce();
      expect(fixture.nativeElement.querySelector('p').textContent).toContain('ready WORKING');
    } finally {
      fixture.destroy();
    }
  });

  it('休息期間重新同步，後端提前結束時停止倒數並恢復定位', () => {
    const {fixture, getAttendance, gps} = setup(of(onBreak));
    try {
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('.break-status').textContent).toBe('56:10');
      expect(gps.start).not.toHaveBeenCalled();
      getAttendance
        .mockReturnValueOnce(throwError(() => new HttpErrorResponse({status: 503})))
        .mockReturnValue(of({...working, breakUsed: true}));

      vi.advanceTimersByTime(5_000);
      fixture.detectChanges();
      expect(getAttendance).toHaveBeenCalledTimes(2);
      expect(fixture.nativeElement.querySelector('.break-status')).not.toBeNull();
      expect(gps.start).not.toHaveBeenCalled();

      vi.advanceTimersByTime(5_000);
      fixture.detectChanges();
      expect(getAttendance).toHaveBeenCalledTimes(3);
      expect(fixture.nativeElement.querySelector('.break-status')).toBeNull();
      expect(gps.start).toHaveBeenCalledOnce();
    } finally {
      fixture.destroy();
    }
  });

  it('到零時仍等後端確認，剩餘時間四捨五入到零不會連續送查詢', () => {
    const {fixture, getAttendance, gps} = setup(of({...onBreak, remainingBreakSeconds: 2}));
    try {
      getAttendance
        .mockReturnValueOnce(of({...onBreak, remainingBreakSeconds: 0}))
        .mockReturnValue(of(working));

      vi.advanceTimersByTime(2_000);
      fixture.detectChanges();
      expect(getAttendance).toHaveBeenCalledTimes(2);
      expect(fixture.nativeElement.querySelector('.break-status').textContent).toBe('00:00');
      expect(gps.start).not.toHaveBeenCalled();

      vi.advanceTimersByTime(4_999);
      expect(getAttendance).toHaveBeenCalledTimes(2);
      vi.advanceTimersByTime(1);
      fixture.detectChanges();
      expect(getAttendance).toHaveBeenCalledTimes(3);
      expect(fixture.nativeElement.querySelector('.break-status')).toBeNull();
      expect(gps.start).toHaveBeenCalledOnce();
    } finally {
      fixture.destroy();
    }
  });

  it.each([
    {status: 401, state: 'error'},
    {status: 403, state: 'error'},
    {status: 400, error: {message: '尚未打上班卡'}, state: 'not-clocked-in'},
  ])('確認目前無法回報時停止定位與自動重試 $status', ({status, error, state}) => {
    const {fixture, getAttendance, gps} = setup();
    try {
      getAttendance.mockReturnValue(throwError(() => new HttpErrorResponse({status, error})));
      vi.advanceTimersByTime(120_000);
      fixture.detectChanges();
      expect(getAttendance).toHaveBeenCalledTimes(2);
      expect(gps.stop).toHaveBeenCalledOnce();
      expect(fixture.nativeElement.querySelector('p').textContent.trim()).toBe(state);
    } finally {
      fixture.destroy();
    }
  });

  it('下班成功後，較早的查詢回應無法重新啟動定位', () => {
    const {fixture, getAttendance, gps} = setup();
    try {
      const previousPoll = new Subject<AttendanceRecordDto>();
      getAttendance.mockReturnValue(previousPoll);
      vi.advanceTimersByTime(60_000);
      fixture.detectChanges();
      (fixture.nativeElement.querySelector('button') as HTMLButtonElement).click();

      previousPoll.next(working);
      vi.advanceTimersByTime(60_000);
      fixture.detectChanges();
      expect(gps.start).toHaveBeenCalledOnce();
      expect(gps.stop).toHaveBeenCalledOnce();
      expect(fixture.nativeElement.querySelector('p').textContent).toContain('CLOCKED_OUT');
    } finally {
      fixture.destroy();
    }
  });
});

describe('今日 GPS 里程', () => {
  afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

  it('唯讀欄位隨 GPS 顯示即時里程，收車後改為待結算或最終值', () => {
    vi.useFakeTimers();
    const date = new Intl.DateTimeFormat('sv-SE', {timeZone: 'Asia/Taipei'}).format(new Date());
    const attendance: AttendanceRecordDto = {
      id: 1, driverShiftId: 1, driverId: 1, workDate: date, clockInAt: `${date}T08:00:00`, clockOutAt: null,
      breakUsed: false, breakStartedAt: null, breakEndsAt: null, remainingBreakSeconds: 0,
      status: 'WORKING', gpsAllowed: true,
    };
    const baseMileage: MileageLogResponse = {
      id: null, driverId: 1, date, startTime: null, endTime: null,
      startOdometer: null, endOdometer: null, actualDistance: null, actualDurationMinutes: null,
      vehicleCumulativeMileageKm: 32_102.125,
    };
    const runningMileage: MileageLogResponse = {
      ...baseMileage, id: 1, startTime: `${date}T08:10:00`, gpsStartOdometerKm: 32_102.125,
    };
    const firstReading: MileageLogResponse = {...runningMileage, liveOdometerKm: 32_104.25, liveDistanceKm: 2.125};
    const secondReading: MileageLogResponse = {...runningMileage, liveOdometerKm: 32_106.5, liveDistanceKm: 4.375};
    const pendingMileage: MileageLogResponse = {...runningMileage, endTime: `${date}T11:00:00`};
    const settledMileage: MileageLogResponse = {
      ...pendingMileage, gpsDistanceKm: 8.6, gpsEndOdometerKm: 32_110.725, mileageSettledAt: `${date}T11:01:00`,
    };
    const getTodayMileage = vi.fn(() => of(baseMileage));
    const startMileage = vi.fn(() => of(runningMileage));
    const endMileage = vi.fn(() => of(pendingMileage));
    const lastUploadedAt = signal<Date | null>(null);
    vi.spyOn(DriverDashboard.prototype, 'ngAfterViewInit').mockImplementation(() => {});
    TestBed.configureTestingModule({
      imports: [DriverDashboard],
      providers: [
        {provide: DriverAuthService, useValue: {user: signal(null)}},
        {provide: DriverOperationsService, useValue: {
          getTodayMileage, startMileage, endMileage,
          getTodayAttendance: () => of(attendance), getTodayTasks: () => EMPTY, getPublishedShifts: () => EMPTY,
          getProfile: () => EMPTY, getLeaveRequests: () => of([]),
        }},
        {provide: DriverWeatherService, useValue: {getCurrentWeather: () => EMPTY}},
        {provide: DriverGpsTrackingService, useValue: {
          start: vi.fn(), stop: vi.fn(), locationError: signal(null), lastUploadedAt,
        }},
        {provide: DriverChatSocketService, useValue: {pushes$: EMPTY, connected$: EMPTY, connect: vi.fn(), disconnect: vi.fn()}},
        {provide: Router, useValue: {}},
        {provide: MatBottomSheet, useValue: {}},
      ],
    });
    const fixture = TestBed.createComponent(DriverDashboard);
    try {
      fixture.detectChanges();
      const drawer = fixture.nativeElement.querySelector('.attendance-drawer-handle') as HTMLButtonElement;
      drawer.click();
      const panel = fixture.nativeElement.querySelector('.mileage-panel') as HTMLElement;
      const [departure, returned] = panel.querySelectorAll('input');
      const start = panel.querySelector<HTMLButtonElement>('.mileage-start-button')!;
      const end = panel.querySelector<HTMLButtonElement>('.mileage-end-button')!;
      expect(departure.readOnly).toBe(true);
      expect(returned.readOnly).toBe(true);
      expect(departure.value).toBe('32,102.125 km');
      expect(returned.value).toBe('');
      expect(start.disabled).toBe(false);
      expect(end.disabled).toBe(true);
      expect(panel.querySelectorAll('button')).toHaveLength(2);

      start.click();
      fixture.detectChanges();
      expect(startMileage).toHaveBeenCalledExactlyOnceWith();
      expect(start.disabled).toBe(true);
      expect(end.disabled).toBe(false);

      lastUploadedAt.set(new Date());
      getTodayMileage.mockReturnValue(of(firstReading));
      vi.advanceTimersByTime(3_000);
      fixture.detectChanges();
      expect(departure.value).toBe('32,102.125 km');
      expect(returned.value).toBe('32,104.25 km');
      expect(panel.textContent).toContain('2.125 km');

      const simulation = (fixture.componentInstance as unknown as {
        simulatedLocation: WritableSignal<GpsPingRequest | null>;
      }).simulatedLocation;
      const delayedReading = new Subject<MileageLogResponse>();
      getTodayMileage.mockReturnValueOnce(delayedReading);
      simulation.set({lat: 22.62, lng: 120.3});
      vi.advanceTimersByTime(3_000);
      const readsInFlight = getTodayMileage.mock.calls.length;
      simulation.set({lat: 22.63, lng: 120.3});
      vi.advanceTimersByTime(3_000);
      expect(getTodayMileage).toHaveBeenCalledTimes(readsInFlight);
      delayedReading.next(firstReading);
      delayedReading.complete();
      getTodayMileage.mockReturnValue(of(secondReading));
      vi.advanceTimersByTime(3_000);
      fixture.detectChanges();
      expect(returned.value).toBe('32,106.5 km');
      expect(panel.textContent).toContain('4.375 km');
      const readsAfterMovement = getTodayMileage.mock.calls.length;
      vi.advanceTimersByTime(3_000);
      expect(getTodayMileage).toHaveBeenCalledTimes(readsAfterMovement);

      drawer.click();
      fixture.detectChanges();
      simulation.set({lat: 22.635, lng: 120.3});
      vi.advanceTimersByTime(3_000);
      expect(getTodayMileage).toHaveBeenCalledTimes(readsAfterMovement);
      drawer.click();
      fixture.detectChanges();
      expect(getTodayMileage).toHaveBeenCalledTimes(readsAfterMovement + 1);

      const outdatedReading = new Subject<MileageLogResponse>();
      getTodayMileage.mockReturnValueOnce(outdatedReading);
      simulation.set({lat: 22.64, lng: 120.3});
      vi.advanceTimersByTime(3_000);
      expect(outdatedReading.observed).toBe(true);
      end.click();
      expect(outdatedReading.observed).toBe(false);
      outdatedReading.next(secondReading);
      fixture.detectChanges();
      expect(endMileage).toHaveBeenCalledExactlyOnceWith();
      expect(end.disabled).toBe(true);
      expect(returned.value).toBe('待結算');
      expect(panel.querySelectorAll('button')).toHaveLength(2);

      getTodayMileage.mockReturnValue(of(settledMileage));
      vi.advanceTimersByTime(60_000);
      fixture.detectChanges();
      expect(returned.value).toBe('32,110.725 km');
      expect(panel.textContent).toContain('8.6 km');
      expect(panel.querySelectorAll('button')).toHaveLength(2);
    } finally {
      fixture.destroy();
    }
  });
});
