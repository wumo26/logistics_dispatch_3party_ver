ALTER TABLE schedule_months ADD COLUMN revision_open BIT(1) NOT NULL DEFAULT b'0';

ALTER TABLE driver_shifts
    ADD COLUMN draft_only BIT(1) NOT NULL DEFAULT b'0',
    ADD COLUMN draft_shift_type ENUM ('UNASSIGNED', 'WORK', 'DAY_OFF', 'LEAVE') NULL,
    ADD COLUMN draft_work_start TIME NULL,
    ADD COLUMN draft_work_end TIME NULL,
    ADD COLUMN draft_change_reason VARCHAR(255) NULL;
