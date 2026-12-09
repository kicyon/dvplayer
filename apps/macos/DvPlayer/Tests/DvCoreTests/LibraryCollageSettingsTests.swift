import Foundation
import XCTest
@testable import DvCore

final class LibraryCollageSettingsTests: XCTestCase {
    private func decode(_ json: String) throws -> AppSettings {
        try JSONDecoder().decode(AppSettings.self, from: Data(json.utf8))
    }

    func testExistingSettingsWithoutCollagesStillDecode() throws {
        let settings = try decode(#"{"sources":[{"id":"server-a","name":"My PMS","kind":"plex","base":"http://127.0.0.1:32400","username":"","password":""}],"pageSize":30}"#)
        XCTAssertEqual(settings.sources.map(\.id), ["server-a"])
        XCTAssertEqual(settings.pageSize, 30)
        XCTAssertTrue(settings.libraryCollages.isEmpty)
    }

    func testLegacyGlobalFlagsDoNotEnableServers() throws {
        let settings = try decode(#"{"autoLibraryCollage":true,"libraryCollageKinds":["plex"],"libraryCollageStyle":"tilt"}"#)
        XCTAssertTrue(settings.libraryCollages.isEmpty)
        // 旧的全局开关不再写进任何服务器；新默认是开启（三端一致）。
        XCTAssertTrue(LibraryCollageOptions().enabled)
        XCTAssertEqual(LibraryCollageOptions().style, .slice)
    }

    func testServersKeepIndependentChoicesAcrossRoundTrip() throws {
        var settings = AppSettings()
        settings.libraryCollages["server-a"] = LibraryCollageOptions(enabled: true, style: .tilt)
        settings.libraryCollages["server-b"] = LibraryCollageOptions(enabled: false, style: .slice)
        let reloaded = try JSONDecoder().decode(AppSettings.self,
            from: JSONEncoder().encode(settings))
        XCTAssertEqual(reloaded.libraryCollages, settings.libraryCollages)
        XCTAssertTrue(reloaded.libraryCollages["server-a"]!.enabled)
        XCTAssertFalse(reloaded.libraryCollages["server-b"]!.enabled)
    }

    func testUnknownStyleFallsBackWithoutDiscardingEnabledFlag() throws {
        let settings = try decode(#"{"libraryCollages":{"a":{"enabled":true,"style":"future-style"}}}"#)
        XCTAssertEqual(settings.libraryCollages["a"], LibraryCollageOptions(enabled: true))
    }

    func testMalformedEntryDoesNotDiscardOtherServer() throws {
        let settings = try decode(#"{"libraryCollages":{"a":false,"b":{"enabled":true,"style":"tilt"}}}"#)
        XCTAssertEqual(settings.libraryCollages["a"], LibraryCollageOptions())
        XCTAssertEqual(settings.libraryCollages["b"], LibraryCollageOptions(enabled: true, style: .tilt))
    }

    func testBadCollageContainerDoesNotResetUnrelatedSettings() throws {
        let settings = try decode(#"{"libraryCollages":"broken","pageSize":120,"autoConnect":false}"#)
        XCTAssertTrue(settings.libraryCollages.isEmpty)
        XCTAssertEqual(settings.pageSize, 120)
        XCTAssertFalse(settings.autoConnect)
    }

    func testMalformedOptionsUseSafeDefaults() throws {
        let settings = try decode(#"{"libraryCollages":{"a":{"enabled":"yes","style":42},"b":{}}}"#)
        XCTAssertEqual(settings.libraryCollages["a"], LibraryCollageOptions())
        XCTAssertEqual(settings.libraryCollages["b"], LibraryCollageOptions())
    }

}
