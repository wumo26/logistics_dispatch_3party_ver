import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { beforeEach, describe, expect, it } from 'vitest';
import * as XLSX from 'xlsx';

import { OrderDto, StoreDto, WarehouseDto } from '../../../../core/services/dispatch-api.models';
import { OrderReview } from './order-review';

const HEADER = ['訂單編號', '門市', '出貨倉', '品項', '箱數', '配送日期', '備註'];

const STORE: StoreDto = {
  id: 11,
  storeCode: 'ST-001',
  name: '高雄左營店',
  address: '高雄市左營區博愛三路 1 號',
  lat: 23,
  lng: 120,
  receivingStart: '09:00',
  receivingEnd: '18:00',
  status: 'ACTIVE',
};

const WAREHOUSE: WarehouseDto = {
  id: 21,
  warehouseCode: 'WH-001',
  name: '高雄倉',
  lat: 23,
  lng: 120,
  isActive: true,
};
const KAOHSIUNG_WAREHOUSE: WarehouseDto = {
  ...WAREHOUSE, id: 22, warehouseCode: 'WH-KHH', name: '高雄鼓山物流站',
};

function savedOrder(id: number, orderNumber: string): OrderDto {
  return {
    id,
    orderNumber,
    storeId: 11,
    warehouseId: 21,
    boxCount: 1,
    notes: '',
    deliveryDate: '2026-01-05',
    status: 'PENDING_CONFIRM',
  };
}

/** 組一個 change 事件，內容跟使用者真的選檔一樣（含 input.value 會被清掉）。 */
function fileEvent(rows: unknown[][]): Event {
  const workbook = XLSX.utils.book_new();
  XLSX.utils.book_append_sheet(
    workbook,
    XLSX.utils.aoa_to_sheet(rows, { cellDates: true }),
    '訂單',
  );
  const buffer = XLSX.write(workbook, { bookType: 'xlsx', type: 'array' }) as ArrayBuffer;

  return {
    target: { files: [new File([buffer], 'orders.xlsx')], value: 'orders.xlsx' },
  } as unknown as Event;
}

describe('OrderReview', () => {
  let fixture: ComponentFixture<OrderReview>;
  let component: OrderReview;
  let httpTesting: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });

    httpTesting = TestBed.inject(HttpTestingController);
    openPage([]);
  });

  function openPage(orders: OrderDto[]): void {
    fixture = TestBed.createComponent(OrderReview);
    component = fixture.componentInstance;
    fixture.detectChanges();

    httpTesting.expectOne('/api/orders').flush(orders);
    httpTesting.expectOne('/api/stores').flush([STORE]);
    httpTesting.expectOne('/api/warehouses').flush([WAREHOUSE, KAOHSIUNG_WAREHOUSE]);
    httpTesting.expectOne('/api/products').flush([]);
    fixture.detectChanges();
  }

  it('新增商品到主檔後可在訂單選取並自動帶入代碼與單位', () => {
    const view = fixture.nativeElement as HTMLElement;
    view.querySelector<HTMLButtonElement>('.create-product-button')!.click();
    fixture.detectChanges();
    const dialog = view.querySelector('.product-modal')!;
    const type = (input: HTMLInputElement, value: string) => {
      input.value = value;
      input.dispatchEvent(new Event('input'));
    };
    type(dialog.querySelector<HTMLInputElement>('[name="name"]')!, '冷泡茶');
    type(dialog.querySelector<HTMLInputElement>('[name="code"]')!, 'TEA-01');
    type(dialog.querySelector<HTMLInputElement>('[name="unit"]')!, '瓶');
    dialog.querySelector('form')!.dispatchEvent(new Event('submit', {cancelable: true}));
    const product = {id: 8, code: 'TEA-01', name: '冷泡茶', unit: '瓶'};
    const create = httpTesting.expectOne('/api/products');
    expect(create.request.method).toBe('POST');
    expect(create.request.body).toEqual({code: 'TEA-01', name: '冷泡茶', unit: '瓶'});
    create.flush(product);
    httpTesting.expectOne('/api/products').flush([product]);

    component.openCreateOrder();
    httpTesting.expectOne('/api/warehouses/21/eligible-stores').flush([STORE]);
    component.updateOrderNumber('storeId', {target: {value: '11'}} as unknown as Event);
    fixture.detectChanges();
    view.querySelector<HTMLButtonElement>('.order-items-editor header button')!.click();
    fixture.detectChanges();
    const select = view.querySelector<HTMLSelectElement>('.order-product-select')!;
    select.value = '8';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    const row = select.closest('article')!;
    expect(Array.from(row.querySelectorAll<HTMLInputElement>('input[readonly]')).map(input => input.value))
      .toEqual(['TEA-01', '瓶']);
    type(row.querySelector<HTMLInputElement>('.order-item-note input')!, '請直立放置');
    component.submitOrder();

    const order = httpTesting.expectOne('/api/orders');
    expect(order.request.body.items).toEqual([{
      productId: 8, productCode: 'TEA-01', itemName: '冷泡茶', expectedQuantity: 1,
      unit: '瓶', sequence: 1, notes: '請直立放置',
    }]);
    order.flush(savedOrder(8, 'DEMO-PRODUCT'));
  });

  it('切換倉庫後只顯示可配送的門市，清掉不適用的選取', () => {
    component.openCreateOrder();
    httpTesting.expectOne('/api/warehouses/21/eligible-stores').flush([STORE]);
    fixture.detectChanges();
    const selectors = fixture.nativeElement as HTMLElement;
    const warehouse = selectors.querySelector<HTMLSelectElement>('select[name="warehouseId"]')!;
    const store = selectors.querySelector<HTMLSelectElement>('select[name="storeId"]')!;
    store.value = '11';
    store.dispatchEvent(new Event('change'));
    expect(component.orderForm().storeId).toBe(11);

    warehouse.value = '22';
    warehouse.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(store.disabled).toBe(true);
    httpTesting.expectOne('/api/warehouses/22/eligible-stores').flush([
      {id: 7, storeCode: 'KHH-101', name: '美術館門市'},
      {id: 8, storeCode: 'KHH-102', name: '內惟門市'},
      {id: 9, storeCode: 'KHH-103', name: '青海門市'},
    ]);
    fixture.detectChanges();

    expect(Array.from(store.options).filter(option => !option.disabled).map(option => option.value)).toEqual(['7', '8', '9']);
    expect(store.value).toBe('0');
    expect(component.orderForm().storeId).toBe(0);

    store.value = '9';
    store.dispatchEvent(new Event('change'));
    component.submitOrder();
    const request = httpTesting.expectOne('/api/orders');
    expect(request.request.body).toMatchObject({warehouseId: 22, storeId: 9});
    request.flush({...savedOrder(1, 'NEW-ORDER'), warehouseId: 22, storeId: 9});
  });

  it('主管確認後才刪除主檔商品，舊訂單仍可保留原品項', () => {
    const product = {id: 8, code: 'TEA-01', name: '冷泡茶', unit: '瓶'};
    const item = {id: 30, productId: product.id, productCode: product.code, itemName: product.name,
      expectedQuantity: 3, unit: product.unit};
    fixture.destroy();
    openPage([{...savedOrder(31, 'DEMO-ORDER'), items: [item]}]);

    const view = fixture.nativeElement as HTMLElement;
    view.querySelector<HTMLButtonElement>('.manage-product-button')!.click();
    httpTesting.expectOne('/api/products').flush([product]);
    fixture.detectChanges();
    const manager = view.querySelector('.product-manager')!;
    manager.querySelector<HTMLButtonElement>('.product-manager-list button')!.click();
    fixture.detectChanges();
    expect(manager.textContent).toContain('確定刪除「冷泡茶」');
    httpTesting.expectNone('/api/products/8');
    manager.querySelector<HTMLButtonElement>('.product-delete-confirmation .button-secondary')!.click();
    fixture.detectChanges();
    httpTesting.expectNone('/api/products/8');

    manager.querySelector<HTMLButtonElement>('.product-manager-list button')!.click();
    fixture.detectChanges();
    manager.querySelector<HTMLButtonElement>('.product-delete-confirmation .danger-button')!.click();
    const request = httpTesting.expectOne('/api/products/8');
    expect(request.request.method).toBe('DELETE');
    request.flush(null, {status: 204, statusText: 'No Content'});
    fixture.detectChanges();
    expect(manager.textContent).toContain('商品主檔尚無商品');

    manager.querySelector<HTMLButtonElement>('.modal-close')!.click();
    component.openEditOrder(component.orders()[0]);
    httpTesting.expectOne('/api/warehouses/21/eligible-stores').flush([STORE]);
    fixture.detectChanges();
    const selection = view.querySelector<HTMLSelectElement>('.order-product-select')!;
    expect(selection.selectedOptions[0].textContent).toBe('冷泡茶');
    expect(selection.querySelector('option[value="8"]')).toBeNull();
    component.submitOrder();
    const save = httpTesting.expectOne('/api/orders/31');
    expect(save.request.body.items[0]).toMatchObject({productId: null, productCode: 'TEA-01', expectedQuantity: 3});
    save.flush({...savedOrder(31, 'DEMO-ORDER'), items: [{...item, productId: null}]});
  });

  it('已完成預設查台灣今天，選日期後按完成日期查詢', () => {
    const taipeiDate = new Intl.DateTimeFormat('sv-SE', {timeZone: 'Asia/Taipei'});
    const today = taipeiDate.format(new Date());
    const yesterday = taipeiDate.format(new Date(Date.now() - 86_400_000));
    const pending = {...savedOrder(10, 'PENDING'), deliveryDate: yesterday};
    const completed = (id: number, orderNumber: string, deliveryDate: string, completionDate?: string): OrderDto =>
      ({...savedOrder(id, orderNumber), status: 'COMPLETED', deliveryDate, completionDate});
    fixture.destroy();
    openPage([
      pending,
      completed(11, 'DONE-TODAY', yesterday, today),
      completed(12, 'DONE-YESTERDAY', today, yesterday),
      completed(13, 'MISSING-COMPLETION', today),
    ]);
    const selectDate = (index: number, date: string) => {
      const field = (fixture.nativeElement as HTMLElement).querySelectorAll<HTMLInputElement>('.date-filter-field input')[index];
      field.value = date;
      field.dispatchEvent(new Event('input'));
      fixture.detectChanges();
    };
    const visibleIds = () => component.filteredOrders().map(order => order.id);

    selectDate(0, yesterday);
    expect(visibleIds()).toEqual(['PENDING']);
    component.setFilter('已完成');
    fixture.detectChanges();
    expect(component.displayedDates()).toEqual({from: today, to: today});
    expect(visibleIds()).toEqual(['DONE-TODAY']);

    selectDate(0, yesterday);
    expect(visibleIds()).toEqual(['DONE-YESTERDAY']);
    selectDate(1, today);
    expect(visibleIds()).toEqual(['DONE-TODAY', 'DONE-YESTERDAY']);
    component.clearFilterDates();
    expect(visibleIds()).toEqual(['DONE-TODAY']);
    component.setFilter('待總部確認');
    expect(component.displayedDates().from).toBe(yesterday);
  });

  it('解析後開預覽，錯誤列標紅且不列入可匯入筆數', async () => {
    await component.onImportFileSelected(
      fileEvent([
        HEADER,
        ['SO-001', '高雄左營店', '高雄倉', '常溫', 2, '2026-01-05', ''],
        ['SO-002', '不存在的店', '高雄倉', '常溫', 1, '2026-01-05', ''],
      ]),
    );
    fixture.detectChanges();

    const state = component.importState();
    expect(state.stage).toBe('preview');

    const host = fixture.nativeElement as HTMLElement;
    expect(host.querySelectorAll('.import-table tbody tr')).toHaveLength(2);
    expect(host.querySelectorAll('.import-row-error')).toHaveLength(1);
    expect(host.textContent).toContain('找不到門市：不存在的店');
  });

  it('以單一批次請求建立全部通過驗證的訂單', async () => {
    await component.onImportFileSelected(
      fileEvent([
        HEADER,
        ['SO-001', '高雄左營店', '高雄倉', '常溫', 1, '2026-01-05', ''],
        ['SO-002', '高雄左營店', '高雄倉', '常溫', 1, '2026-01-05', ''],
        ['SO-003', '高雄左營店', '高雄倉', '常溫', 1, '2026-01-05', ''],
      ]),
    );

    component.confirmImport();

    const request = httpTesting.expectOne('/api/orders/batch');
    expect(request.request.method).toBe('POST');
    expect(request.request.body.orders.map((order: OrderDto) => order.orderNumber)).toEqual([
      'SO-001',
      'SO-002',
      'SO-003',
    ]);
    request.flush([savedOrder(1, 'SO-001'), savedOrder(2, 'SO-002'), savedOrder(3, 'SO-003')]);

    const state = component.importState();
    expect(state).toMatchObject({ stage: 'done', succeeded: 3, failures: [] });
    expect(component.orders().map((order) => order.id)).toEqual(['SO-001', 'SO-002', 'SO-003']);
  });

  it('批次建立失敗時不將任何訂單加入清單', async () => {
    await component.onImportFileSelected(
      fileEvent([
        HEADER,
        ['SO-001', '高雄左營店', '高雄倉', '常溫', 1, '2026-01-05', ''],
        ['SO-002', '高雄左營店', '高雄倉', '常溫', 1, '2026-01-05', ''],
      ]),
    );

    component.confirmImport();

    httpTesting
      .expectOne('/api/orders/batch')
      .flush(
        { success: false, message: '訂單編號已存在：SO-002' },
        { status: 400, statusText: 'Bad Request' },
      );

    const state = component.importState();
    expect(state).toMatchObject({ stage: 'done', succeeded: 0 });
    expect(state.stage === 'done' && state.failures).toEqual([
      { row: 2, orderNumber: 'SO-001', message: '訂單編號已存在：SO-002' },
      { row: 3, orderNumber: 'SO-002', message: '訂單編號已存在：SO-002' },
    ]);
    expect(component.orders()).toEqual([]);
  });

  it('匯入流程不會動到新增/編輯表單的狀態', async () => {
    component.openCreateOrder();
    httpTesting.expectOne('/api/warehouses/21/eligible-stores').flush([STORE]);
    expect(component.activeForm()).toBe('create');

    await component.onImportFileSelected(
      fileEvent([HEADER, ['SO-004', '高雄左營店', '高雄倉', '常溫', 1, '2026-01-05', '']]),
    );
    fixture.detectChanges();

    // 匯入把表單關掉，兩個 modal 不會疊在一起
    expect(component.activeForm()).toBeNull();
    expect((fixture.nativeElement as HTMLElement).querySelectorAll('.order-form')).toHaveLength(0);

    component.closeImport();
    fixture.detectChanges();

    expect(component.importState()).toEqual({ stage: 'idle' });
    expect((fixture.nativeElement as HTMLElement).querySelectorAll('.import-table')).toHaveLength(
      0,
    );
  });

  it('新增訂單時自動產生唯讀訂單編號', () => {
    component.openCreateOrder();
    httpTesting.expectOne('/api/warehouses/21/eligible-stores').flush([STORE]);
    fixture.detectChanges();

    expect(component.orderForm().orderNumber).toMatch(/^DO-\d{8}-[A-F0-9]{8}$/);

    const orderNumberInput = (fixture.nativeElement as HTMLElement).querySelector<HTMLInputElement>(
      '.order-form input[readonly]',
    );
    expect(orderNumberInput?.value).toBe(component.orderForm().orderNumber);
    expect(orderNumberInput?.readOnly).toBe(true);
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('系統自動產生');
  });

  it('檔案格式不對時停在 failed，不會送出任何請求', async () => {
    await component.onImportFileSelected(
      fileEvent([
        ['訂單編號', '品項'],
        ['SO-005', '常溫'],
      ]),
    );
    fixture.detectChanges();

    const state = component.importState();
    expect(state.stage).toBe('failed');
    expect(state.stage === 'failed' && state.message).toContain('缺少必要欄位');

    httpTesting.verify();
  });
});
