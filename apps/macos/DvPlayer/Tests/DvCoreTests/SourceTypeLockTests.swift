import XCTest
@testable import DvCore

final class SourceTypeLockTests: XCTestCase {
    func testEditingAnExistingSourceKeepsItsKind() {
        let existing = SourceConfig(id: "src-1", name: "客厅", kind: "plex",
                                    base: "http://127.0.0.1:32400")
        XCTAssertEqual(SourceTypeLock.effectiveKind(existing, selected: "local"), "plex")
        XCTAssertEqual(SourceTypeLock.effectiveKind(existing, selected: "emby"), "plex")
    }

    func testNewSourceUsesSelectedKind() {
        XCTAssertEqual(SourceTypeLock.effectiveKind(nil, selected: "emby"), "emby")
    }
}
