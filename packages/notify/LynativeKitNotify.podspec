require 'json'

package = JSON.parse(File.read(File.join(__dir__, 'package.json')))

Pod::Spec.new do |s|
  s.name = 'LynativeKitNotify'
  s.version = package['version']
  s.summary = 'Message notifications, launch payload, network watch and background continuity.'
  s.description = 'Part of lynativekit: native Lynx plugins whose JS contract is documented in README.md (npm package @lynativekit/notify).'
  s.homepage = 'https://github.com/life20230602/lynativekit'
  s.license = { :type => 'MIT', :file => 'LICENSE' }
  s.author = 'lynativekit contributors'
  # Installed from npm and used with :path (see lynativekit.rb in @lynativekit/core); not on the CocoaPods trunk.
  s.source = { :path => '.' }
  s.platform = :ios, '15.0'
  s.swift_versions = ['5.0']
  s.static_framework = true
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.source_files = 'ios/**/*.{h,m,swift}'
  s.frameworks = 'UserNotifications', 'Network', 'AudioToolbox'
  s.dependency 'Lynx', '4.2.0'
  s.dependency 'LynativeKitCore', s.version.to_s
end
