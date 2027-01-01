import Foundation

// VpnTunnel.swift needs only this type from the app.
struct AppError: LocalizedError {
  let message: String
  init(_ message: String) { self.message = message }
  var errorDescription: String? { message }
}
