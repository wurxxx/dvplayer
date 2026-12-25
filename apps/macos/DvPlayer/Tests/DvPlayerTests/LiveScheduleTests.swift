import XCTest
import DvCore
@testable import DvPlayer

final class LiveScheduleTests: XCTestCase {
    private func programme(_ id: String, start: Int64 = 10, end: Int64? = 20,
                           allowed: Bool = true, live: Bool = false,
                           play: String? = "source:unit") -> LiveProgramme {
        LiveProgramme(id: id, title: id, startMs: start, endMs: end,
                      canCatchup: allowed, isLive: live, playItemId: play)
    }

    func testBoundaryUsesPlaybackUnitAndListsNewestFirst() {
        let rows = [programme("previous", start: 0, end: 10, play: "source:previous"),
                    programme("finished"),
                    programme("current", start: 20, end: 30),
                    programme("future", start: 30, end: 40, live: true)]
        let catchups = LiveSchedule.catchups(rows, channelId: "source:channel", nowMs: 20)
        XCTAssertEqual(catchups.map { $0.itemId }, ["source:unit", "source:previous"])
        XCTAssertEqual(catchups.first?.programme.id, "finished")
        XCTAssertEqual(LiveSchedule.currentProgramme(rows, nowMs: 20)?.id, "current")
    }

    func testRejectsUnauthorizedOrInvalidCatchupTargets() {
        let rows = [programme("disabled", allowed: false), programme("stillLive", live: true),
                    programme("missing", play: nil),
                    programme("blank", play: " \n"), programme("channel", play: "source:channel"),
                    programme("unknownEnd", end: nil), programme("invalid", end: 10)]
        XCTAssertTrue(LiveSchedule.catchups(rows, channelId: "source:channel", nowMs: 20).isEmpty)
    }

    func testLiveFlagCannotPromoteFinishedOrFutureRows() {
        let rows = [programme("stale", live: true), programme("early", start: 21, end: 30, live: true)]
        XCTAssertNil(LiveSchedule.currentProgramme(rows, nowMs: 20))
        let open = programme("open", end: nil, live: true)
        XCTAssertEqual(LiveSchedule.currentProgramme([open], nowMs: 20)?.id, "open")
    }
}
