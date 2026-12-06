import {type WritableSignal} from '@angular/core';
import {TestBed} from '@angular/core/testing';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {LiveFleetMap, type MapPoint} from './live-fleet-map';

const STORAGE_KEY = 'test-dispatch-map';
const KAOHSIUNG = {lng: 120.285, lat: 22.6524, zoom: 14.5, bearing: -30};
const WAREHOUSE: MapPoint = {id: 3, label: '高雄物流站', detail: '', lat: 22.652, lng: 120.285};
const DRIVER: MapPoint = {id: 1, label: '司機', detail: '', lat: 22.655, lng: 120.283};
const OTHER_WAREHOUSE: MapPoint = {id: 4, label: '北部物流站', detail: '', lat: 25.06, lng: 121.49};

function mockMap() {
  return {
    getCenter: vi.fn(() => ({wrap: () => ({lng: KAOHSIUNG.lng, lat: KAOHSIUNG.lat})})),
    getZoom: vi.fn(() => KAOHSIUNG.zoom),
    getBearing: vi.fn(() => KAOHSIUNG.bearing),
    getSource: vi.fn(() => ({setData: vi.fn()})),
    jumpTo: vi.fn(),
    remove: vi.fn(),
  };
}

describe('今日調度地圖範圍', () => {
  beforeEach(() => {
    TestBed.configureTestingModule({imports: [LiveFleetMap]});
    // The test replaces MapLibre's camera without loading tiles or WebGL.
    TestBed.overrideTemplate(LiveFleetMap, '');
  });

  afterEach(() => {
    localStorage.removeItem(`${STORAGE_KEY}:camera:3`);
    localStorage.removeItem(`${STORAGE_KEY}:camera:4`);
  });

  function setup() {
    const fixture = TestBed.createComponent(LiveFleetMap);
    const camera = fixture.componentInstance as unknown as {
      map: ReturnType<typeof mockMap>;
      mapReady: WritableSignal<boolean>;
      fitToPoints(points: MapPoint[], remember?: boolean): void;
      focusDrivers(): void;
      rememberCamera(): void;
    };
    camera.map = mockMap();
    camera.mapReady.set(true);
    const fit = vi.spyOn(camera, 'fitToPoints');
    fixture.componentRef.setInput('cameraStorageKey', STORAGE_KEY);
    return {fixture, camera, fit};
  }

  it('restores the saved camera and leaves it in place when route and driver points arrive', () => {
    localStorage.setItem(`${STORAGE_KEY}:camera:3`, JSON.stringify(KAOHSIUNG));
    const {fixture, camera, fit} = setup();
    fixture.detectChanges();
    fixture.componentRef.setInput('cameraWarehouseId', 3);
    fixture.detectChanges();
    fixture.componentRef.setInput('warehousePoint', WAREHOUSE);
    fixture.componentRef.setInput('showDriverPoints', true);
    fixture.componentRef.setInput('driverPoints', [DRIVER]);
    fixture.detectChanges();

    expect(camera.map.jumpTo).toHaveBeenCalledOnce();
    expect(camera.map.jumpTo).toHaveBeenCalledWith({
      center: [KAOHSIUNG.lng, KAOHSIUNG.lat], zoom: KAOHSIUNG.zoom, bearing: KAOHSIUNG.bearing,
    });
    expect(fit).not.toHaveBeenCalled();

    camera.focusDrivers();
    expect(fit).toHaveBeenCalledWith([DRIVER], true);
  });

  it('focuses the newly selected warehouse even with cached camera, remote drivers, or hidden stores', () => {
    const {fixture, camera, fit} = setup();
    fixture.componentRef.setInput('cameraWarehouseId', 3);
    fixture.componentRef.setInput('warehousePoint', WAREHOUSE);
    fixture.detectChanges();
    camera.rememberCamera();
    expect(JSON.parse(localStorage.getItem(`${STORAGE_KEY}:camera:3`)!)).toEqual(KAOHSIUNG);
    fit.mockClear();

    localStorage.setItem(`${STORAGE_KEY}:camera:4`, JSON.stringify(KAOHSIUNG));
    fixture.componentRef.setInput('showPoints', false);
    fixture.componentRef.setInput('showDriverPoints', true);
    fixture.componentRef.setInput('driverPoints', [DRIVER]);
    fixture.componentRef.setInput('storePoints', [{...WAREHOUSE, id: 20}]);
    fixture.componentRef.setInput('cameraWarehouseId', 4);
    fixture.detectChanges();
    expect(camera.map.jumpTo).not.toHaveBeenCalled();

    fixture.componentRef.setInput('warehousePoint', OTHER_WAREHOUSE);
    fixture.detectChanges();
    expect(camera.map.jumpTo).toHaveBeenLastCalledWith({
      center: [OTHER_WAREHOUSE.lng, OTHER_WAREHOUSE.lat], zoom: 13, bearing: 0,
    }, {rememberFleetCamera: true});
    fixture.componentRef.setInput('driverPoints', [{...DRIVER, lat: 22.66}]);
    fixture.detectChanges();
    expect(camera.map.jumpTo).toHaveBeenCalledOnce();
    expect(fit).not.toHaveBeenCalled();

    fixture.componentRef.setInput('cameraWarehouseId', 3);
    fixture.componentRef.setInput('warehousePoint', WAREHOUSE);
    fixture.detectChanges();
    expect(camera.map.jumpTo).toHaveBeenLastCalledWith({
      center: [WAREHOUSE.lng, WAREHOUSE.lat], zoom: 13, bearing: 0,
    }, {rememberFleetCamera: true});
  });

  it('opens at the selected warehouse if the saved camera is invalid and the store layer is hidden', () => {
    localStorage.setItem(`${STORAGE_KEY}:camera:4`, JSON.stringify({...KAOHSIUNG, zoom: 200}));
    const {fixture, camera, fit} = setup();
    fixture.componentRef.setInput('cameraWarehouseId', 4);
    fixture.componentRef.setInput('warehousePoint', OTHER_WAREHOUSE);
    fixture.componentRef.setInput('showPoints', false);
    fixture.componentRef.setInput('showDriverPoints', true);
    fixture.componentRef.setInput('driverPoints', [DRIVER]);
    fixture.detectChanges();

    expect(camera.map.jumpTo).not.toHaveBeenCalled();
    expect(fit).toHaveBeenCalledExactlyOnceWith([OTHER_WAREHOUSE]);
  });
});
