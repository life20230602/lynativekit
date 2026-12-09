# Adds a pod for every installed @lynativekit/* package (each package ships its podspec at its root).
#
# Podfile:
#     require_relative '../node_modules/@lynativekit/core/lynativekit'
#
#     target 'YourApp' do
#       use_lynativekit!                                  # every installed package
#       # use_lynativekit!(only: %w[notify scan])         # just these (core is always added)
#       # use_lynativekit!(except: %w[media])             # all but these
#     end
#
# LynativeKitMedia depends on SparklingMethod, which is not on the CocoaPods trunk: add it with :podspec in the
# same target, or leave media out.
require 'pathname'

def use_lynativekit!(only: nil, except: [])
  scope = Pathname.new(File.expand_path('..', __dir__))
  root = Pathname.new(Pod::Config.instance.installation_root.to_s)
  only = only&.map(&:to_s)
  except = except.map(&:to_s)
  found = false
  Dir.glob(scope.join('*', '*.podspec').to_s).sort.each do |spec|
    dir = Pathname.new(File.dirname(spec))
    name = dir.basename.to_s
    found ||= name == 'core'
    next if name != 'core' && only && !only.include?(name)
    next if name != 'core' && except.include?(name)
    pod File.basename(spec, '.podspec'), :path => dir.relative_path_from(root).to_s
  end
  raise "lynativekit: @lynativekit/core not found in #{scope}" unless found
end
