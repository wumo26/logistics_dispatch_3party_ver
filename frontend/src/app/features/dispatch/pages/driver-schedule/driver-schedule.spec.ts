import {ANIMATION_MODULE_TYPE} from '@angular/core';
import {ComponentFixture, TestBed} from '@angular/core/testing';
import {of} from 'rxjs';
import {DriverSchedule} from './driver-schedule';
import {DispatchApiService} from '../../../../core/services/dispatch-api.service';
import {
  DriverLeaveBatchDto,
  DriverLeaveRequestDto,
  DriverMonthlyLeaveSummaryDto,
  DriverShiftDto,
} from '../../../../core/services/dispatch-api.models';

describe('後台月班表圖示', () => {
  let fixture: ComponentFixture<DriverSchedule>;
  const updateBatch = vi.fn((_monthId: number, updates: DriverShiftDto[]) => of(updates));
  const month = {id: 1, scheduleMonth: '2026-09-01', status: 'PUBLISHED'};
  const withdraw = vi.fn(() => of({...month, revisionOpen: true}));
  const publish = vi.fn(() => of({...month, revisionOpen: false}));
  const getMonthlyLeaveSummary = vi.fn((driverId: number, month: string) => of(monthlyLeaveSummary([], driverId, month)));
  const getScheduleShifts = vi.fn();
  const approveBatch = vi.fn();

  function leave(overrides: Partial<DriverLeaveRequestDto> = {}): DriverLeaveRequestDto {
    return {
      id: 1, batchId: null, requestMode: 'PREPLANNED', driverId: 1, driverName: '測試司機', driverShiftId: 1,
      workDate: '2026-09-01', requestedLeaveType: 'SICK', leaveType: 'SICK', fullDay: false,
      leaveStart: '08:00:00', leaveEnd: '10:30:00', requestReason: '回診', evidencePhotoUrl: null,
      status: 'PENDING', submissionSource: 'DRIVER', decisionReason: null, requestedAt: '2026-08-26T12:00:00',
      reviewedByAdminId: null, reviewedBy: null, reviewedAt: null, typeChangeReason: null,
      typeChangedAt: null, typeChangedBy: null, driverReadAt: null, lastUpdatedAt: '2026-08-26T12:00:00', ...overrides,
    };
  }

  function monthlyLeaveSummary(records: DriverLeaveRequestDto[], driverId = 1, month = '2026-09'): DriverMonthlyLeaveSummaryDto {
    return {driverId, driverName: '測試司機', month, hasLeaveRecords: records.length > 0, emptyMessage: null, records};
  }

  function leaveBatch(batchId: string, items: DriverLeaveRequestDto[]): DriverLeaveBatchDto {
    return {
      batchId, driverId: 1, driverName: '測試司機', leaveType: 'SICK', workDates: items.map(item => item.workDate),
      requestReason: '回診', status: 'PENDING', decisionReason: null, requestedAt: '2026-08-26T12:00:00',
      reviewedBy: null, reviewedAt: null, items,
    };
  }

  beforeEach(async () => {
    updateBatch.mockClear();
    withdraw.mockClear();
    publish.mockClear();
    getMonthlyLeaveSummary.mockReset();
    approveBatch.mockReset();
    const shifts = (['WORK', 'DAY_OFF', 'LEAVE', 'UNASSIGNED'] as const).map((shiftType, index) => ({
      id: index + 1, driverId: 1, scheduleMonthId: 1, workDate: `2026-09-0${index + 1}`, shiftType,
      workStart: '08:00:00', workEnd: '17:00:00', overtimeMinutes: 0, changeReason: '', version: 0,
    }));
    getScheduleShifts.mockReset();
    getScheduleShifts.mockReturnValue(of(shifts));
    TestBed.configureTestingModule({imports: [DriverSchedule], providers: [
      {provide: ANIMATION_MODULE_TYPE, useValue: 'NoopAnimations'},
      {provide: DispatchApiService, useValue: {
        getDrivers: () => of([{id: 1, account: 'DRV001', name: '測試司機', isActive: true}]),
        getScheduleMonth: () => of(month),
        getScheduleMonthShifts: getScheduleShifts,
        getPendingLeaveRequests: () => of([]), getPendingLeaveBatches: () => of([]),
        getDriverMonthlyLeaveSummary: getMonthlyLeaveSummary, approveLeaveBatch: approveBatch,
        updateDriverShiftsBatch: updateBatch,
        withdrawScheduleMonth: withdraw,
        publishScheduleMonth: publish,
      }},
    ]});
    fixture = TestBed.createComponent(DriverSchedule); fixture.componentInstance.selectedMonth.set('2026-09');
    fixture.detectChanges(); await fixture.whenStable(); fixture.detectChanges();
  });
  afterEach(() => { fixture.destroy(); vi.useRealTimers(); });

  it('上班、休假、請假、未排定都加圖示，保留文字及欄頭日期', () => {
    const buttons = Array.from(fixture.nativeElement.querySelectorAll('.shift-cell')) as HTMLButtonElement[];
    expect(buttons.map(button => button.querySelector('mat-icon')?.textContent?.trim())).toEqual(['work_outline', 'free_breakfast', 'event_busy', 'event_note']);
    expect(buttons.map(button => button.querySelector('span')?.textContent?.trim())).toEqual(['上班', '休假', '請假', '未排定']);
    expect(fixture.nativeElement.querySelectorAll('thead th')).toHaveLength(31);
  });

  it('週日固定公休也有圖示，不變成可編輯班次', () => {
    const sundays = Array.from(fixture.nativeElement.querySelectorAll('td.is-sunday')) as HTMLElement[];
    expect(sundays).toHaveLength(4);
    for (const cell of sundays) {
      expect(cell.querySelector('mat-icon')?.textContent?.trim()).toBe('free_breakfast');
      expect(cell.textContent).toContain('公休');
      expect(cell.querySelector('button')).toBeNull();
    }
  });

  it('週日如已有正式上班班次，顯示上班且計入統計', () => {
    const page = fixture.componentInstance;
    const originalShift = page.shifts()[0];
    page.shifts.update(shifts => [...shifts, {...originalShift, id: 8, workDate: '2026-09-06'}]);
    fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    expect(host.querySelector('td span.shift-cell.is-work')?.textContent).toContain('上班');
    expect(host.querySelectorAll('td.is-sunday')).toHaveLength(3);
    expect(page.summary().work).toBe(2);
  });

  it('草稿可多選指定班次並一次代排請假，休假和既有請假保持原樣', () => {
    vi.useFakeTimers({toFake: ['Date']});
    vi.setSystemTime(new Date('2026-08-31T04:00:00Z'));
    fixture.componentInstance.scheduleMonth.update(month => month && {...month, status: 'DRAFT'});
    fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    host.querySelector<HTMLButtonElement>('.batch-leave-actions button')!.click();
    fixture.detectChanges();

    const cells = host.querySelectorAll<HTMLButtonElement>('.shift-cell');
    expect(cells[1].disabled).toBe(true);
    expect(cells[2].disabled).toBe(true);
    cells[0].click();
    cells[3].click();
    fixture.detectChanges();

    const reason = host.querySelector<HTMLInputElement>('.batch-leave-form input')!;
    reason.value = '主管代排';
    reason.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    host.querySelector<HTMLButtonElement>('.batch-leave-form button')!.click();
    expect(updateBatch).toHaveBeenCalledWith(1, [
      expect.objectContaining({id: 1, shiftType: 'LEAVE', changeReason: '主管代排'}),
      expect.objectContaining({id: 4, shiftType: 'LEAVE', changeReason: '主管代排'}),
    ]);
  });

  it('撤回只開啟修訂，按重新發布才送出發布請求', () => {
    const host = fixture.nativeElement as HTMLElement;
    const buttons = () => Array.from(host.querySelectorAll<HTMLButtonElement>('.schedule-actions button'));
    buttons().find(button => button.textContent?.includes('撤回發布'))!.click();
    fixture.detectChanges();
    expect(withdraw).toHaveBeenCalledWith(1);
    expect(publish).not.toHaveBeenCalled();
    expect(host.textContent).toContain('修訂草稿');
    expect(host.textContent).toContain('出勤繼續使用上一版');

    buttons().find(button => button.textContent?.includes('重新發布'))!.click();
    fixture.detectChanges();
    expect(publish).toHaveBeenCalledWith(1);
    expect(fixture.componentInstance.isRevisionOpen()).toBe(false);
  });

  it('多日請假顯示各日或共用時段，並將核准理由送給司機', () => {
    const firstItem = leave({batchId: 'different'});
    const secondItem = leave({id: 2, batchId: 'different', workDate: '2026-09-02', fullDay: true, leaveStart: null, leaveEnd: null});
    const sharedItems = [leave({id: 3, batchId: 'same', workDate: '2026-09-03'}), leave({id: 4, batchId: 'same', workDate: '2026-09-04'})];
    const different = leaveBatch('different', [firstItem, secondItem]);
    fixture.componentInstance.pendingLeaveBatches.set([different, leaveBatch('same', sharedItems)]);
    fixture.detectChanges();

    const host = fixture.nativeElement as HTMLElement;
    const cards = host.querySelectorAll<HTMLElement>('section[aria-labelledby="planned-leave-review-title"] article');
    const dates = cards[0].querySelectorAll('.leave-batch-dates li');
    expect(dates[0].textContent).toMatch(/2026-09-01\s*08:00～10:30/);
    expect(dates[1].textContent).toMatch(/2026-09-02\s*整天/);
    expect(cards[1].textContent).toContain('每日 08:00～10:30');

    const reason = cards[0].querySelector('textarea')!;
    reason.value = '已確認回診';
    reason.dispatchEvent(new Event('input'));
    const approved = {...firstItem, status: 'APPROVED' as const, decisionReason: reason.value};
    approveBatch.mockReturnValue(of({...different, status: 'APPROVED', decisionReason: reason.value}));
    getMonthlyLeaveSummary.mockReturnValueOnce(of(monthlyLeaveSummary([approved])));
    cards[0].querySelector<HTMLButtonElement>('.primary-action')!.click();
    fixture.detectChanges();

    expect(approveBatch).toHaveBeenCalledWith('different', '已確認回診');
    expect(host.querySelector('.leave-batch-dates')).toBeNull();
    expect(host.querySelector('td.has-leave-record')?.textContent).toContain('部分請假');
  });

  it('月班表直接顯示三種已核准的請假時段，保留原本上班班別', () => {
    const approvedModes = ['PREPLANNED', 'TEMPORARY', 'MAKEUP'] as const;
    const records = approvedModes.map((requestMode, index) => leave({
      id: index + 1, workDate: `2026-09-0${index + 1}`, requestMode, status: 'APPROVED',
      leaveStart: `${index + 12}:00:00`, leaveEnd: `${index + 13}:00:00`,
    }));
    records.push(leave({id: 4, workDate: '2026-09-04', requestMode: 'MAKEUP', status: 'APPROVED', leaveType: 'ABSENT'}));
    records.push(leave({id: 5, workDate: '2026-09-04'}));
    getMonthlyLeaveSummary.mockClear();
    getMonthlyLeaveSummary.mockReturnValueOnce(of(monthlyLeaveSummary(records)));
    getScheduleShifts.mockReturnValueOnce(of(fixture.componentInstance.shifts().map(shift => ({...shift, shiftType: 'WORK'}))));
    const host = fixture.nativeElement as HTMLElement;
    host.querySelector<HTMLButtonElement>('button[aria-label="重新整理預排請假"]')!.click();
    fixture.detectChanges();

    expect(getMonthlyLeaveSummary).toHaveBeenCalledExactlyOnceWith(1, '2026-09');
    const cells = Array.from(host.querySelectorAll<HTMLButtonElement>('td.has-leave-record .shift-cell.is-work'));
    expect(cells.map(cell => cell.title)).toEqual([
      '上班。已核准病假 12:00～13:00', '上班。已核准病假 13:00～14:00', '上班。已核准病假 14:00～15:00',
    ]);
    expect(cells.every(cell => cell.textContent?.includes('部分請假'))).toBe(true);
  });
});
