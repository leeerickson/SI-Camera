#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

/// Runs a block and turns an Objective-C exception into a Swift-visible failure.
/// AVFoundation throws NSInvalidArgumentException for output settings a phone does not
/// support; this lets the app fall back to defaults instead of crashing.
@interface SIObjC : NSObject
+ (nullable NSString *)catchException:(void (NS_NOESCAPE ^)(void))block;
@end

NS_ASSUME_NONNULL_END
