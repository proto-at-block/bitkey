#!/bin/bash

set -euo pipefail

PACKAGE=$1
LIB=$2
FRAMEWORK=$3
if [ -z "$PACKAGE" ]; then
  echo "$0: missing package name" >&2
  exit 1
fi
if [ -z "$LIB" ]; then
  echo "$0: missing library name" >&2
  exit 1
fi
if [ -z "$FRAMEWORK" ]; then
  echo "$0: missing framework name" >&2
  exit 1
fi

find_root() {
	RUST_ROOT=$(git rev-parse --show-toplevel)/app/rust

	if [[ ! -d $RUST_ROOT ]]; then
		echo "$0: unable to find app/rust directory" >&2
		exit 1
	fi
}

find_sim_triple() {
	case $(uname -m) in
	    x86_64)
	    	echo -n x86_64-apple-ios
		;;
	    aarch64 | arm64)
	    	echo -n aarch64-apple-ios-sim
		;;
	    *)
		echo "Unsupported architecture: $(uname -m)" >&2
		exit 1
		;;
	esac
}

build() {
	local target=$1

	# rustup only detects rust-toolchain.toml in the cwd
	(
		cd "$RUST_ROOT"
		rustup target add $target
		
		# Set platform-specific environment variables
		if [[ $target == *apple-ios* ]]; then
			IOS_VERSION="15.2"
			export IPHONEOS_DEPLOYMENT_TARGET=$IOS_VERSION
			
			# Clear any existing flags
			unset CFLAGS CXXFLAGS RUSTFLAGS ASMFLAGS
			
			# Determine build type and set appropriate flags
			if [[ $target == *simulator* ]] || [[ $target == *sim ]]; then
				SDK_TYPE="iphonesimulator"
				VERSION_FLAG="-mios-simulator-version-min=$IOS_VERSION"
			else
				SDK_TYPE="iphoneos"
				VERSION_FLAG="-miphoneos-version-min=$IOS_VERSION"
			fi
			
			export CFLAGS="$VERSION_FLAG"
			export CXXFLAGS="$VERSION_FLAG"
			export RUSTFLAGS="-C link-arg=$VERSION_FLAG"
			
			# Ensure we're using the right SDK
			export SDKROOT="$(xcrun --sdk $SDK_TYPE --show-sdk-path)"
		fi
		
		cargo build \
			--lib \
			--package=$PACKAGE \
			--release \
			--target=$target \
			--locked
	)
}

# Package the Rust static library as a library XCFramework, not a framework
# XCFramework. Swift Package Manager embeds every binary framework in the app.
# A framework that holds a static library gets linked into the executable and
# then embedded as an empty placeholder dylib, which carries a temporary build
# path and differs on every build. A library XCFramework is only linked.
lib() {
	local library_root=$1
	shift
	local targets=$*

	mkdir -p "$library_root"
	lipo \
		-create $(printf "$BUILD_TARGET/%s/release/lib$LIB.a\n" $targets) \
		-output "$library_root/lib$LIB.a"
}

bindgen() {
	local target=$1
	local swift_root=$2

	(
		cd "$RUST_ROOT"
		cargo run \
			--bin uniffi-bindgen \
			generate \
			--library $BUILD_TARGET/$target/release/lib$LIB.dylib \
			--language swift \
			--no-format \
			--out-dir $swift_root
	)
}

# Each library keeps its header and module map in its own folder, because
# Xcode copies the headers of every library XCFramework into one include folder.
headers() {
	local library_headers=$1/Headers/$FRAMEWORK
	mkdir -p "$library_headers"

	local swift_root=$2
	cp "$swift_root/$FRAMEWORK.h" "$library_headers"
	cp "$swift_root/$FRAMEWORK.modulemap" "$library_headers/module.modulemap"
}

library() {
	local library_root=$RUST_BUILD_DIRECTORY/ios/$1/$FRAMEWORK
	shift
	local targets=$*

	for target in $targets; do
		build $target
	done

	rm -rf -- "$library_root"
	lib "$library_root" $targets
	local swift_root=$RUST_BUILD_DIRECTORY/uniffi/swift
	bindgen $target $swift_root
	headers "$library_root" "$swift_root"
}

xcframework() {
	local output=$RUST_BUILD_DIRECTORY/ios/$FRAMEWORK.xcframework

	local args=()
	for platform in $*; do
		local library_root=$RUST_BUILD_DIRECTORY/ios/$platform/$FRAMEWORK
		args+=(-library "$library_root/lib$LIB.a" -headers "$library_root/Headers")
	done

	[ -d "$output" ] && rm -rf "$output"
	xcodebuild \
		-create-xcframework \
		"${args[@]}" \
		-output "$output"
}

find_root
RUST_BUILD_DIRECTORY=$RUST_ROOT/_build/rust
BUILD_TARGET=$RUST_BUILD_DIRECTORY/target

if [ "${IOS_SIMULATOR_ONLY:-false}" = "true" ]; then
  echo "Building iOS simulator target only"
  library ios-sim $(find_sim_triple)
  xcframework ios-sim
elif [ -n "${CI:-}" ]; then
  echo "Building iOS device target only"
  library ios aarch64-apple-ios
  xcframework ios
else
  echo "Building iOS device and simulator targets"
  library ios aarch64-apple-ios
  library ios-sim $(find_sim_triple)
  xcframework ios ios-sim
fi
