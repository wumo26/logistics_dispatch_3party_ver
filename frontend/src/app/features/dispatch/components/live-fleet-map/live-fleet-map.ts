import {
  AfterViewInit,
  Component,
  ElementRef,
  OnDestroy,
  ViewChild,
  computed, effect, inject, input, signal,
} from '@angular/core';
import {DOCUMENT} from '@angular/common';
import {MatIconModule} from '@angular/material/icon';
import type * as maplibregl from 'maplibre-gl';

const OPEN_FREE_MAP_STYLE = 'https://tiles.openfreemap.org/styles/liberty';
const FLEET_ROUTE_SOURCE_ID = 'dispatch-fleet-routes';
const FLEET_ROUTE_LAYER_ID = 'dispatch-fleet-route-lines';
const MAX_MAP_ZOOM = 19;
const WAREHOUSE_FOCUS_ZOOM = 13;

interface StoredMapCamera {
  lng: number;
  lat: number;
  zoom: number;
  bearing: number;
}

/** 地圖上的一個點。倉庫與門市共用同一個型別，差別只在畫出來的樣式 */
export interface MapPoint {
  id: number;
  label: string;   // 名稱
  detail: string;  // tooltip 第二行
  /** 額外資訊會同時出現在地圖提示與右側定位清單。 */
  details?: string[];
  lat: number;
  lng: number;
}

/** 一位司機到預計下一站或回倉的道路路線。 */
export interface RouteLine {
  id: number;                   // routeId，同時決定配色
  label: string;                // tooltip：司機名
  points: [number, number][];   // [緯度, 經度]
}

interface RenderedPoint {
  marker: maplibregl.Marker;
  popup: maplibregl.Popup;
  content: string;
}

/**
 * 路線配色。避開既有的三個寫死色：倉庫 #e0ad76、門市 #63d1c6、司機 #7ee787，
 * 否則線會跟點混成同一色。超過六條就從頭循環。
 */
const ROUTE_LINE_COLORS = ['#7aa2f7', '#f7768e', '#bb9af7', '#e0af68', '#2ac3de', '#9ece6a'];

@Component({
  selector: 'app-live-fleet-map',
  imports: [MatIconModule],
  templateUrl: './live-fleet-map.html',
  styleUrl: './live-fleet-map.scss',
})
export class LiveFleetMap implements AfterViewInit, OnDestroy {
  private readonly document = inject(DOCUMENT);
  @ViewChild('mapCanvas') private readonly mapCanvas?: ElementRef<HTMLDivElement>;
  /** 今天這一倉的倉庫位置，還沒載到時為 null */
  readonly warehousePoint = input<MapPoint | null>(null);
  protected readonly mapTitle = computed(() => {
    const warehouse = this.warehousePoint();
    return warehouse ? `${warehouse.label}配送地圖` : '配送區域地圖';
  });
  /**
   * 今天要配送的門市。兩個 input 都給預設值是必要的 ——
   * fleet-monitor 用同一支元件但不傳資料，改成 input.required() 那頁會直接壞掉。
   */
  readonly storePoints = input<MapPoint[]>([]);
  /** 圖層開關。關掉只是不畫，資料仍在，重開不必重新取得 */
  readonly showPoints = input(true);
  /** 司機即時位置。 */
  readonly driverPoints = input<MapPoint[]>([]);
  /** 司機圖層開關，跟 showPoints 分開：門市是靜態資料，司機位置背後是持續輪詢 */
  readonly showDriverPoints = input(false);
  /** 從最新定位到下一間待配送門市的路線。 */
  readonly routeLines = input<RouteLine[]>([]);
  /** 路線圖層開關 */
  readonly showRouteLines = input(false);
  /** 今日調度可依選定倉庫記住地圖中心、縮放和方向。 */
  readonly cameraStorageKey = input<string | null>(null);
  readonly cameraWarehouseId = input(0);
  readonly resizable = input(false);
  private readonly cameraScope = computed(() => {
    const key = this.cameraStorageKey();
    const warehouseId = this.cameraWarehouseId();
    return key && warehouseId > 0 ? `${key}:camera:${warehouseId}` : null;
  });
  protected readonly mapHeight = signal(430);
  protected readonly isResizingMap = signal(false);
  private maplibre: typeof import('maplibre-gl') | null = null;
  private map?: maplibregl.Map;
  private resizeObserver?: ResizeObserver;
  private pointMarkers: RenderedPoint[] = [];
  private readonly driverMarkers = new Map<number, RenderedPoint>();
  private routeHoverPopup?: maplibregl.Popup;
  /**
   * 地圖是否已建立。用 signal 而不是判斷 this.map，是因為 effect 會早於
   * ngAfterViewInit 執行：那時直接 return 掉之後 input 沒再變動，effect 就不會再跑，
   * 點永遠畫不出來。讀這個 signal 才能讓「地圖建好」這件事本身觸發重畫。
   */
  private readonly mapReady = signal(false);
  /** 已自動框過範圍的倉庫 id，0 代表還沒框過。換倉庫才重框，理由見 fitOnce */
  private fittedWarehouseId = 0;
  private fittedDriverWarehouseId: number | null = null;
  private activeCameraScope: string | null = null;
  private preferredCamera = false;
  private focusNewWarehouse = false;
  private destroyed = false;
  private resizeStart: {pointerY: number; height: number} | null = null;

  constructor() {
    effect(() => {
      const scope = this.cameraScope();
      const warehouse = this.warehousePoint();
      if (!this.mapReady() || !scope) return;
      this.restoreCamera(scope);
      if (!warehouse || warehouse.id !== this.cameraWarehouseId()) return;

      if (this.focusNewWarehouse) {
        this.focusNewWarehouse = false;
        this.fittedWarehouseId = warehouse.id;
        this.map?.jumpTo({
          center: [warehouse.lng, warehouse.lat], zoom: WAREHOUSE_FOCUS_ZOOM, bearing: 0,
        }, {rememberFleetCamera: true});
      } else if (!this.preferredCamera) {
        this.fitOnce(warehouse, []);
      }
    });

    effect(() => {
      const warehouse = this.warehousePoint();
      const stores = this.storePoints();
      const visible = this.showPoints();
      if (!this.mapReady()) return;
      this.drawPoints(warehouse, stores, visible);
    });

    effect(() => {
      if (!this.mapReady()) return;
      this.drawDriverPoints(this.showDriverPoints() ? this.driverPoints() : []);
    });

    effect(() => {
      if (!this.mapReady() || this.cameraStorageKey()) return;
      if (!this.showDriverPoints()) {
        this.fittedDriverWarehouseId = null;
        return;
      }
      const warehouse = this.warehousePoint();
      const warehouseId = warehouse?.id ?? 0;
      const drivers = this.driverPoints();
      if (drivers.length === 0 || this.fittedDriverWarehouseId === warehouseId) return;

      const stops = this.showPoints() ? this.storePoints() : [];
      const points = this.showPoints() && warehouse ? [warehouse, ...stops] : stops;
      this.fitToPoints([...points, ...drivers]);
      this.fittedDriverWarehouseId = warehouseId;
    });

    effect(() => {
      const lines = this.routeLines();
      const linesVisible = this.showRouteLines();
      if (!this.mapReady()) return;
      this.drawLines(lines, linesVisible);
    });
  }

  ngAfterViewInit(): void {
    void this.initializeMap();
  }

  private async initializeMap(): Promise<void> {
    const canvas = this.mapCanvas?.nativeElement;
    if (!canvas) {
      return;
    }

    await this.loadMapLibreStyles();
    const maplibregl = await import('maplibre-gl');
    if (this.destroyed) return;
    maplibregl.setWorkerUrl('/maplibre/maplibre-gl-worker.mjs');
    this.maplibre = maplibregl;
    this.activeCameraScope = this.cameraScope();
    const savedCamera = this.readCamera(this.activeCameraScope);
    this.preferredCamera = savedCamera !== null;
    this.map = new maplibregl.Map({
      container: canvas,
      center: savedCamera ? [savedCamera.lng, savedCamera.lat] : [120.3014, 22.6273],
      zoom: savedCamera?.zoom ?? 12,
      bearing: savedCamera?.bearing ?? 0,
      maxZoom: MAX_MAP_ZOOM,
      maxPitch: 0,
      dragRotate: true,
      touchZoomRotate: true,
      touchPitch: false,
      pitchWithRotate: false,
      attributionControl: {},
      style: OPEN_FREE_MAP_STYLE,
    });
    this.map.addControl(
      new maplibregl.NavigationControl({showCompass: true, showZoom: false, visualizePitch: false}),
      'top-left',
    );

    this.resizeObserver = new ResizeObserver(() => {
      const activeMap = this.map;
      if (activeMap?.getContainer().isConnected) {
        activeMap.resize();
      }
    });
    this.resizeObserver.observe(canvas);
    requestAnimationFrame(() => this.map?.resize());
    this.map.on('moveend', (event) => {
      if (event.originalEvent || 'rememberFleetCamera' in event) this.rememberCamera();
    });
    this.map.once('load', () => this.mapReady.set(true));
  }

  protected focusDrivers(): void {
    this.fitToPoints(this.driverPoints(), true);
  }

  private restoreCamera(scope: string): void {
    if (this.activeCameraScope === scope) return;
    this.focusNewWarehouse = this.activeCameraScope !== null;
    this.activeCameraScope = scope;
    this.fittedWarehouseId = 0;
    this.fittedDriverWarehouseId = null;
    const camera = this.focusNewWarehouse ? null : this.readCamera(scope);
    this.preferredCamera = camera !== null;
    if (camera) {
      this.map?.jumpTo({center: [camera.lng, camera.lat], zoom: camera.zoom, bearing: camera.bearing});
    }
  }

  private readCamera(scope: string | null): StoredMapCamera | null {
    if (scope === null) return null;
    try {
      const saved = this.document.defaultView?.localStorage.getItem(scope);
      const camera = JSON.parse(saved ?? 'null') as StoredMapCamera | null;
      if (camera && Number.isFinite(camera.lng) && Math.abs(camera.lng) <= 180
        && Number.isFinite(camera.lat) && Math.abs(camera.lat) <= 90
        && Number.isFinite(camera.zoom) && camera.zoom >= -2 && camera.zoom <= MAX_MAP_ZOOM
        && Number.isFinite(camera.bearing)) {
        return camera;
      }
    } catch {
      // 瀏覽器停用儲存或資料無法讀取時，照常顯示地圖。
    }
    return null;
  }

  private rememberCamera(): void {
    const scope = this.cameraScope();
    const map = this.map;
    if (!map || scope === null || scope !== this.activeCameraScope || this.focusNewWarehouse) return;
    this.preferredCamera = true;
    const {lng, lat} = map.getCenter().wrap();
    const camera: StoredMapCamera = {lng, lat, zoom: map.getZoom(), bearing: map.getBearing()};
    try {
      this.document.defaultView?.localStorage.setItem(scope, JSON.stringify(camera));
    } catch {
      // 當前畫面仍保留手動調整的範圍。
    }
  }

  private loadMapLibreStyles(): Promise<void> {
    if (document.querySelector('link[data-maplibre-style]')) return Promise.resolve();

    return new Promise((resolve, reject) => {
      const link = document.createElement('link');
      link.rel = 'stylesheet';
      link.href = '/maplibre/maplibre-gl.css';
      link.dataset['maplibreStyle'] = '';
      link.onload = () => resolve();
      link.onerror = () => reject(new Error('MapLibre 樣式載入失敗'));
      document.head.append(link);
    });
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.resizeObserver?.disconnect();
    this.routeHoverPopup?.remove();
    this.pointMarkers.forEach((point) => this.removePointMarker(point));
    this.driverMarkers.forEach((point) => this.removePointMarker(point));
    this.driverMarkers.clear();
    this.map?.remove();
    this.map = undefined;
  }

  protected startMapResize(event: PointerEvent): void {
    if (!this.resizable()) return;
    event.preventDefault();
    this.resizeStart = {pointerY: event.clientY, height: this.mapHeight()};
    (event.currentTarget as HTMLElement).setPointerCapture(event.pointerId);
    this.isResizingMap.set(true);
  }

  protected resizeMap(event: PointerEvent): void {
    if (!this.resizeStart) return;
    this.mapHeight.set(this.clampMapHeight(this.resizeStart.height + event.clientY - this.resizeStart.pointerY));
  }

  protected finishMapResize(event: PointerEvent): void {
    const handle = event.currentTarget as HTMLElement;
    if (handle.hasPointerCapture(event.pointerId)) handle.releasePointerCapture(event.pointerId);
    this.resizeStart = null;
    this.isResizingMap.set(false);
  }

  protected adjustMapHeight(event: KeyboardEvent): void {
    const step = 40;
    if (event.key === 'ArrowDown') this.mapHeight.update((height) => this.clampMapHeight(height + step));
    else if (event.key === 'ArrowUp') this.mapHeight.update((height) => this.clampMapHeight(height - step));
    else if (event.key === 'Home') this.mapHeight.set(300);
    else if (event.key === 'End') this.mapHeight.set(this.maxMapHeight());
    else return;
    event.preventDefault();
  }

  protected maxMapHeight(): number {
    return typeof window === 'undefined'
      ? 760
      : Math.max(430, Math.min(760, Math.floor(window.innerHeight * 0.75)));
  }

  private clampMapHeight(height: number): number {
    return Math.max(300, Math.min(this.maxMapHeight(), height));
  }

  private drawPoints(
    warehouse: MapPoint | null,
    stores: MapPoint[],
    visible: boolean,
  ): void {
    const map = this.map;
    if (!map) return;
    this.pointMarkers.forEach((point) => this.removePointMarker(point));
    this.pointMarkers = [];
    if (!visible) return;
    if (warehouse) {
      const rendered = this.createPointMarker(warehouse, 'warehouse', `倉庫｜${warehouse.label}`);
      if (rendered) this.pointMarkers.push(rendered);
    }
    for (const store of stores) {
      const rendered = this.createPointMarker(store, 'store', this.tooltipContent(store));
      if (rendered) this.pointMarkers.push(rendered);
    }
    if (!this.cameraStorageKey()) this.fitOnce(warehouse, stores);
  }

  private drawDriverPoints(drivers: MapPoint[]): void {
    const visibleIds = new Set(drivers.map((driver) => driver.id));
    for (const [id, point] of this.driverMarkers) {
      if (visibleIds.has(id)) continue;
      this.removePointMarker(point);
      this.driverMarkers.delete(id);
    }
    for (const driver of drivers) {
      const content = `司機｜${this.tooltipContent(driver)}`;
      const point = this.driverMarkers.get(driver.id);
      if (!point) {
        const rendered = this.createPointMarker(driver, 'driver', content);
        if (rendered) this.driverMarkers.set(driver.id, rendered);
        continue;
      }
      const current = point.marker.getLngLat();
      if (current.lat !== driver.lat || current.lng !== driver.lng) {
        point.marker.setLngLat([driver.lng, driver.lat]);
        point.popup.setLngLat([driver.lng, driver.lat]);
      }
      if (point.content !== content) {
        point.popup.setHTML(content);
        point.content = content;
      }
    }
  }

  private removePointMarker({marker, popup}: RenderedPoint): void {
    marker.remove();
    popup.remove();
  }

  private createPointMarker(point: MapPoint, kind: 'warehouse' | 'store' | 'driver', content: string): RenderedPoint | null {
    const maplibregl = this.maplibre;
    const map = this.map;
    if (!maplibregl || !map) return null;

    const element = document.createElement('span');
    element.className = kind === 'driver'
      ? 'fleet-driver-marker'
      : `map-badge map-badge--${kind}`;
    if (kind !== 'driver') element.textContent = kind === 'warehouse' ? '倉' : '店';
    element.setAttribute('aria-hidden', 'true');

    const popup = new maplibregl.Popup({closeButton: false, closeOnClick: false, offset: 16})
      .setLngLat([point.lng, point.lat])
      .setHTML(content);
    const marker = new maplibregl.Marker({element, anchor: 'center'})
      .setLngLat([point.lng, point.lat])
      .addTo(map);
    element.addEventListener('mouseenter', () => {
      if (!popup.isOpen()) popup.addTo(map);
    });
    element.addEventListener('mouseleave', () => popup.remove());
    return {marker, popup, content};
  }

  private tooltipContent(point: MapPoint): string {
    return [point.label, ...(point.details ?? [point.detail])]
      .filter(Boolean)
      .map((value) => this.escapeTooltip(value))
      .join('<br>');
  }

  private escapeTooltip(value: string): string {
    return value.replace(/[&<>'"]/g, (character) => ({
      '&': '&amp;',
      '<': '&lt;',
      '>': '&gt;',
      "'": '&#39;',
      '"': '&quot;',
    })[character]!);
  }

  /** 將路線座標轉成 MapLibre 使用的 GeoJSON。 */
  private drawLines(lines: RouteLine[], visible: boolean): void {
    const map = this.map;
    if (!map) {
      return;
    }

    const features = visible
      ? lines.filter((line) => line.points.length >= 2).map((line, index) => ({
        type: 'Feature' as const,
        properties: {label: line.label, color: ROUTE_LINE_COLORS[index % ROUTE_LINE_COLORS.length]},
        geometry: {
          type: 'LineString' as const,
          coordinates: line.points.map(([lat, lng]) => [lng, lat]),
        },
      }))
      : [];
    const data = {type: 'FeatureCollection' as const, features};
    const source = map.getSource(FLEET_ROUTE_SOURCE_ID) as maplibregl.GeoJSONSource | undefined;

    if (source) {
      source.setData(data);
      return;
    }

    map.addSource(FLEET_ROUTE_SOURCE_ID, {type: 'geojson', data});
    map.addLayer({
      id: FLEET_ROUTE_LAYER_ID,
      type: 'line',
      source: FLEET_ROUTE_SOURCE_ID,
      paint: {
        'line-color': ['get', 'color'],
        'line-width': 3,
        'line-opacity': 0.85,
      },
      layout: {'line-cap': 'round', 'line-join': 'round'},
    });
    this.bindRouteHover(map);
  }

  private bindRouteHover(map: maplibregl.Map): void {
    map.on('mousemove', FLEET_ROUTE_LAYER_ID, (event) => {
      const feature = event.features?.[0];
      if (!feature) return;
      const label = String(feature.properties?.['label'] ?? '');
      this.routeHoverPopup ??= new this.maplibre!.Popup({closeButton: false, closeOnClick: false, offset: 8});
      this.routeHoverPopup.setLngLat(event.lngLat).setText(label).addTo(map);
      map.getCanvas().style.cursor = 'pointer';
    });
    map.on('mouseleave', FLEET_ROUTE_LAYER_ID, () => {
      this.routeHoverPopup?.remove();
      map.getCanvas().style.cursor = '';
    });
  }

  /**
   * 自動框出所有點，但同一個倉庫只框一次。
   *
   * 每次重畫都 fitBounds 的話，拖一張卡片地圖就跳回全景，使用者放大在看的區域會被蓋掉；
   * 圖層關掉再打開也一樣。換倉庫才需要重新框。
   */
  private fitOnce(warehouse: MapPoint | null, stores: MapPoint[]): void {
    const points = warehouse ? [warehouse, ...stores] : stores;
    const warehouseId = warehouse?.id ?? 0;
    if (points.length === 0 || warehouseId === this.fittedWarehouseId) {
      return;
    }

    this.fittedWarehouseId = warehouseId;
    this.fitToPoints(points);
  }

  private fitToPoints(points: MapPoint[], remember = false): void {
    if (!this.map || !this.maplibre || points.length === 0) return;
    const coordinates = points.map((point) => [point.lng, point.lat] as [number, number]);
    const bounds = new this.maplibre.LngLatBounds(coordinates[0], coordinates[0]);
    coordinates.slice(1).forEach((coordinate) => bounds.extend(coordinate));
    const eventData = remember ? {rememberFleetCamera: true} : undefined;
    this.map.fitBounds(bounds, {padding: 56, maxZoom: 14}, eventData);
  }

}
