import LynativeKitCall
import LynativeKitCore
import LynativeKitExit
import LynativeKitInput
import LynativeKitLocate
import LynativeKitNotify
import LynativeKitResPack
import LynativeKitScan
import LynativeKitStatusBar
import UIKit
#if canImport(LynativeKitMedia)
import LynativeKitMedia
#endif

// Touches one symbol of every plugin so the linker keeps them; the app is never run.
let modules: [AnyClass] = [
  NotifyModule.self, CallModule.self, ScanModule.self, ExitModule.self, StatusBarModule.self, ResPackModule.self,
  LocateModule.self,
  LNKCallViewUI.self, LNKScanCameraUI.self, LNKInput.self, LNKTextArea.self,
]
#if canImport(LynativeKitMedia)
let methods: [AnyClass] = [
  PickAlbumMethod.self, SaveImageMethod.self, ShareImageMethod.self, ShareFileMethod.self, OpenFileMethod.self,
  DecodeVoiceMethod.self, WriteImageFileMethod.self, ClearImageFilesMethod.self,
]
#endif
NotifyCenter.shared.startIfNeeded()
ResPackPlugin.install()
ScanModule.install()
print(HostPlugins.names.module("notify"), modules.count)
UIApplicationMain(CommandLine.argc, CommandLine.unsafeArgv, nil, nil)
