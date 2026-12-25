package org.agentmailbox.app.core;

/** Pure graph. Queue guards add identity, clock, snapshot and printer constraints. */
public enum JobState {
    DRAFT, RECEIVED, AWAITING_CONFIRMATION, OVER_BUDGET, WAITING_FOR_PRINTER, READY_TO_PRINT,
    SENDING, DEVICE_ACCEPTED, PRINT_CONFIRMED, UNCERTAIN, FAILED, CANCELLED, EXPIRED;

    public enum Event {
        SUBMIT, REVIEW, EXCESS, APPROVE_OFFLINE, APPROVE_ONLINE, APPROVE_DIRECT, DISCONNECT, CONNECT,
        INVALIDATE, DROP_AUTO, SEND, ACK, PAPER, LOST, CANCEL, EXPIRE, FAIL
    }

    public boolean pending() {
        return switch (this) {
            case DRAFT, RECEIVED, AWAITING_CONFIRMATION, OVER_BUDGET,
                    WAITING_FOR_PRINTER, READY_TO_PRINT -> true;
            default -> false;
        };
    }

    public JobState next(Event event) {
        if (pending()) {
            switch (event) {
                case CANCEL -> { return CANCELLED; }
                case EXPIRE -> { return EXPIRED; }
                case FAIL -> { return FAILED; }
                case EXCESS -> { if (this != DRAFT) return OVER_BUDGET; }
                default -> {}
            }
        }
        return switch (this) {
            case DRAFT -> require(event == Event.SUBMIT, RECEIVED);
            case RECEIVED, OVER_BUDGET -> require(event == Event.REVIEW, AWAITING_CONFIRMATION);
            case AWAITING_CONFIRMATION -> switch (event) {
                case APPROVE_OFFLINE -> WAITING_FOR_PRINTER;
                case APPROVE_ONLINE, APPROVE_DIRECT -> READY_TO_PRINT;
                default -> throw illegal();
            };
            case WAITING_FOR_PRINTER -> switch (event) {
                case CONNECT -> READY_TO_PRINT;
                case DROP_AUTO -> this;
                case INVALIDATE -> AWAITING_CONFIRMATION;
                default -> throw illegal();
            };
            case READY_TO_PRINT -> switch (event) {
                case DISCONNECT -> WAITING_FOR_PRINTER;
                case DROP_AUTO -> this;
                case INVALIDATE -> AWAITING_CONFIRMATION;
                case SEND -> SENDING;
                default -> throw illegal();
            };
            case SENDING -> switch (event) {
                case ACK -> DEVICE_ACCEPTED;
                case LOST -> UNCERTAIN;
                default -> throw illegal();
            };
            case DEVICE_ACCEPTED -> switch (event) {
                case PAPER -> PRINT_CONFIRMED;
                case LOST -> UNCERTAIN;
                default -> throw illegal();
            };
            case UNCERTAIN -> require(event == Event.PAPER, PRINT_CONFIRMED);
            default -> throw illegal();
        };
    }

    private static JobState require(boolean condition, JobState result) {
        if (!condition) throw illegal();
        return result;
    }
    private static IllegalStateException illegal() { return new IllegalStateException("ILLEGAL_TRANSITION"); }
}
