# Generates VerifyHost.xcodeproj: one empty iOS app target that links every plugin pod.
# usage: ruby make-project.rb && pod install && xcodebuild ... (see README.md)
require 'xcodeproj'

dir = __dir__
path = File.join(dir, 'VerifyHost.xcodeproj')
project = Xcodeproj::Project.new(path)
target = project.new_target(:application, 'VerifyHost', :ios, '15.0')
group = project.main_group.new_group('VerifyHost', 'VerifyHost')
files = Dir[File.join(dir, 'VerifyHost', '*.swift')].sort.map { |f| group.new_file(File.basename(f)) }
target.add_file_references(files)
target.build_configurations.each do |config|
  s = config.build_settings
  s['PRODUCT_BUNDLE_IDENTIFIER'] = 'org.lynativekit.verify'
  s['GENERATE_INFOPLIST_FILE'] = 'YES'
  s['SWIFT_VERSION'] = '5.0'
  s['CODE_SIGNING_ALLOWED'] = 'NO'
  s['IPHONEOS_DEPLOYMENT_TARGET'] = '15.0'
end
project.save
