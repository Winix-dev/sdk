require 'json'
package = JSON.parse(File.read(File.join(__dir__, 'package.json')))
Pod::Spec.new do |s|
  s.name = 'WinixSDK'
  s.version = package['version']
  s.summary = package['description']
  s.homepage = 'https://github.com/Winix-dev/sdk'
  s.license = { :type => 'Winix Attribution SDK License', :file => 'LICENSE' }
  s.author = 'Winix'
  s.source = { :git => 'https://github.com/Winix-dev/sdk.git', :tag => s.version }
  s.platform = :ios, '15.1'
  s.swift_version = '5.0'
  s.source_files = 'native/ios/WinixSDK/**/*.swift', 'ios/**/*.{h,m,mm,swift}'
  s.resource_bundles = { 'WinixSDKPrivacy' => ['native/ios/WinixSDK/PrivacyInfo.xcprivacy'] }
  s.libraries = 'sqlite3'
  s.dependency 'React-Core'
end
