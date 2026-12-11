require 'json'

package = JSON.parse(File.read(File.join(__dir__, 'package.json')))

Pod::Spec.new do |s|
  s.name = 'LynativeKitMedia'
  s.version = package['version']
  s.summary = 'Sparkling methods: pickAlbum, saveImage, shareImage, shareFile, openFile, decodeVoice, writeImageFile, clearImageFiles.'
  s.description = 'Part of lynativekit: native Lynx plugins whose JS contract is documented in README.md (npm package @lynativekit/media).'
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
  s.frameworks = 'Photos', 'PhotosUI', 'AVFoundation', 'ImageIO', 'UniformTypeIdentifiers'
  s.dependency 'Lynx', '4.2.0'
  s.dependency 'LynativeKitCore', s.version.to_s
  s.dependency 'SparklingMethod/Core'
end
