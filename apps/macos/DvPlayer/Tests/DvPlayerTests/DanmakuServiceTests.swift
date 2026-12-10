import Foundation
import XCTest
import DvCore
@testable import DvPlayer

/// 用 URLProtocol 拦请求：只验证 URL 拼接与请求头，不访问网络。
final class DanmakuServiceTests: XCTestCase {

    private final class MockURLProtocol: URLProtocol {
        static var handler: ((URLRequest) -> (Int, [String: String], Data))?

        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

        override func startLoading() {
            guard let handler = Self.handler else {
                client?.urlProtocol(self, didFailWithError: URLError(.unknown))
                return
            }
            let (code, headers, data) = handler(request)
            guard let url = request.url,
                  let response = HTTPURLResponse(url: url, statusCode: code,
                                                 httpVersion: "HTTP/1.1",
                                                 headerFields: headers) else {
                client?.urlProtocol(self, didFailWithError: URLError(.badURL))
                return
            }
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        }

        override func stopLoading() {}
    }

    private var service: DanmakuService!
    private var captured: URLRequest?

    override func setUp() {
        super.setUp()
        captured = nil
        MockURLProtocol.handler = { [weak self] request in
            self?.captured = request
            return (200, ["Content-Type": "application/json"],
                    Data(#"{"animes":[]}"#.utf8))
        }
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [MockURLProtocol.self]
        service = DanmakuService(session: URLSession(configuration: config))
    }

    override func tearDown() {
        MockURLProtocol.handler = nil
        service = nil
        super.tearDown()
    }

    private func customSettings(_ url: String) -> DanmakuSettings {
        let custom = DanmakuSource(name: "自建", url: url)
        var settings = DanmakuSettings()
        settings.customSources = [custom]
        settings.sourceUrl = custom.url
        return settings
    }

    func testCustomSourceKeepsTokenPathAndOmitsSignatureHeaders() async throws {
        let settings = customSettings("http://10.0.0.2:9321/TOKEN")
        let results = try await service.search(title: "某剧", episode: 1, year: nil,
                                               settings: settings, appId: "", appSecret: "")
        XCTAssertTrue(results.isEmpty)
        XCTAssertEqual(captured?.url?.path, "/TOKEN/api/v2/search/episodes")
        XCTAssertNil(captured?.value(forHTTPHeaderField: "X-AppId"))
        XCTAssertNil(captured?.value(forHTTPHeaderField: "X-Timestamp"))
        XCTAssertNil(captured?.value(forHTTPHeaderField: "X-Signature"))
        XCTAssertEqual(captured?.value(forHTTPHeaderField: "Accept"), "application/json")
    }

    func testCustomSourceTrailingSlashStillKeepsToken() async throws {
        let settings = customSettings("http://10.0.0.2:9321/TOKEN/")
        _ = try await service.search(title: "某剧", episode: 1, year: nil,
                                     settings: settings, appId: "", appSecret: "")
        XCTAssertEqual(captured?.url?.path, "/TOKEN/api/v2/search/episodes")
    }

    func testBuiltInSourceWithCredentialsSignsRequest() async throws {
        let settings = DanmakuSettings()
        _ = try await service.search(title: "某剧", episode: 1, year: nil,
                                     settings: settings, appId: "app", appSecret: "secret")
        XCTAssertEqual(captured?.value(forHTTPHeaderField: "X-AppId"), "app")
        XCTAssertNotNil(captured?.value(forHTTPHeaderField: "X-Timestamp"))
        XCTAssertNotNil(captured?.value(forHTTPHeaderField: "X-Signature"))
    }

    func testUnparseableCustomSourceFallsBackToBuiltIn() async throws {
        // 绕过入口校验的坏地址（旧配置）：搜索优雅回退内置源，不强解包崩溃。
        let settings = customSettings("https://ex ample.com")
        let results = try await service.search(title: "某剧", episode: 1, year: nil,
                                               settings: settings, appId: "", appSecret: "")
        XCTAssertTrue(results.isEmpty)
        XCTAssertEqual(captured?.url?.host, "api.dandanplay.net")
    }

    func testUnparseableBaseThrowsInvalidAddress() async {
        // 内置源的调试环境变量指到含空格的地址：URLComponents 解析不了，
        // 应抛出可读错误而不是 `!` 崩溃。
        setenv("DVPLAYER_DANDANPLAY_BASE", "https://ex ample", 1)
        defer { unsetenv("DVPLAYER_DANDANPLAY_BASE") }
        do {
            _ = try await service.search(title: "某剧", episode: 1, year: nil,
                                         settings: DanmakuSettings(), appId: "", appSecret: "")
            XCTFail("解析不了的地址应该抛错")
        } catch let error as DanmakuError {
            if case .invalidAddress = error {
                // 预期：优雅报错
            } else {
                XCTFail("意外的错误：\(error.localizedDescription)")
            }
        } catch {
            XCTFail("意外的错误：\(error)")
        }
    }
}
