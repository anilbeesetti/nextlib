"""Run with python3 ffmpeg/test_setup.py; no SDK downloads or native compilation."""
import os
from http.server import BaseHTTPRequestHandler, HTTPServer
import threading
from pathlib import Path
import shutil
import subprocess
import tempfile
import tarfile


def executable(path, body):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text('#!/bin/bash\nset -eu\n' + body)
    path.chmod(0o755)


with tempfile.TemporaryDirectory(prefix='nextlib setup ') as temp:
    root = Path(temp)
    ffmpeg = root / 'ffmpeg'
    ffmpeg.mkdir()
    shutil.copy(Path(__file__).with_name('setup.sh'), ffmpeg)
    for name in ('mbedtls-3.6.7', 'ffmpeg-9.0.1', 'dav1d-1.5.4', 'libass-0.17.5',
                 'freetype-2.14.1', 'fribidi-1.0.16', 'harfbuzz-14.4.0',
                 'fontconfig-2.16.0', 'expat-2.8.4', 'libunibreak-7.0'):
        (ffmpeg / 'sources' / name).mkdir(parents=True)
    for entry in ('libass-0.17.5/COPYING', 'freetype-2.14.1/docs/FTL.TXT',
                  'fribidi-1.0.16/COPYING', 'harfbuzz-14.4.0/COPYING',
                  'fontconfig-2.16.0/COPYING', 'expat-2.8.4/COPYING', 'libunibreak-7.0/LICENCE'):
        license = ffmpeg / 'sources' / entry
        license.parent.mkdir(parents=True, exist_ok=True)
        license.write_text(entry)
    # Partial previous builds must not suppress a retry.
    (ffmpeg / 'build').mkdir()
    (ffmpeg / 'output').mkdir()
    sdk = root / 'android sdk'
    host = 'darwin-x86_64' if os.uname().sysname == 'Darwin' else 'linux-x86_64'
    clang = sdk / 'ndk/test-ndk/toolchains/llvm/prebuilt' / host / 'bin/clang'
    cmake = sdk / 'cmake/test-cmake/bin/cmake'
    cli = root / 'android cli'
    log = root / 'cli.log'
    executable(cli, 'printf "%s\\n" "$@" > "$CLI_LOG"\nexit 19\n')
    executable(root / 'bin/pkg-config', 'exit 0\n')
    for tool in ('meson', 'ninja', 'nasm', 'gperf'):
        executable(root / 'bin' / tool, 'exit 0\n')
    env = dict(os.environ, PATH=str(root / 'bin') + os.pathsep + os.environ['PATH'], ANDROID_HOME=str(sdk), ANDROID_CLI=str(cli),
               ANDROID_NDK_VERSION='test-ndk', ANDROID_CMAKE_VERSION='test-cmake',
               CLI_LOG=str(log))

    def run():
        return subprocess.run(['bash', str(ffmpeg / 'setup.sh')], env=env,
                              capture_output=True, text=True)

    assert run().returncode == 19, 'CLI install failures must propagate'
    assert log.read_text().splitlines() == [f'--sdk={sdk}', 'sdk', 'install',
                                           'ndk/test-ndk', 'cmake/test-cmake']
    executable(clang, 'exit 0\n')
    assert run().returncode == 19
    assert log.read_text().splitlines()[-1:] == ['cmake/test-cmake']
    assert 'ndk/test-ndk' not in log.read_text().splitlines()
    executable(cli, 'exit 0\n')
    result = run()
    assert result.returncode != 0 and 'installation is incomplete' in result.stderr
    # Stop at the first native build step; installed tools must avoid the CLI.
    executable(cmake, 'echo native-build-reached >&2\nexit 42\n')
    log.unlink()
    result = run()
    assert result.returncode == 42 and 'native-build-reached' in result.stderr, result
    assert not log.exists()
    source = ffmpeg / 'sources/mbedtls-3.6.7'
    shutil.rmtree(source)
    executable(root / 'bin/curl', 'exit 22\n')
    result = run()
    assert result.returncode == 22 and not source.exists()
    assert not list((ffmpeg / 'sources').glob('.download.*'))
    archive = root / 'source.tar.bz2'
    with tarfile.open(archive, 'w:bz2') as tar:
        directory = tarfile.TarInfo('mbedtls-3.6.7')
        directory.type = tarfile.DIRTYPE
        directory.mode = 0o755
        tar.addfile(directory)
    env['SOURCE_ARCHIVE'] = str(archive)
    executable(root / 'bin/curl', 'printf "%s\\n" "$@" > "$CLI_LOG"\ncp "$SOURCE_ARCHIVE" "${@: -1}"\n')
    result = run()
    assert result.returncode == 42 and source.is_dir(), result
    assert 'https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.7/mbedtls-3.6.7.tar.bz2' in log.read_text().splitlines()
    assert not list((ffmpeg / 'sources').glob('.download.*'))

    # Real curl must recover from a dropped transfer and discard partial output.
    real_curl = shutil.which('curl')
    class DownloadHandler(BaseHTTPRequestHandler):
        attempts = 0

        def do_GET(self):
            type(self).attempts += 1
            payload = archive.read_bytes()
            self.send_response(200)
            self.send_header('Content-Length', str(len(payload)))
            self.end_headers()
            self.wfile.write(payload[:10] if self.attempts == 1 else payload)
            self.close_connection = True

        def log_message(self, *args):
            pass

    with HTTPServer(('127.0.0.1', 0), DownloadHandler) as server:
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            shutil.rmtree(source)
            executable(root / 'bin/curl',
                       'exec "$REAL_CURL" "${@:1:$#-3}" "http://127.0.0.1:$TEST_PORT/source" -o "${@: -1}"\n')
            env.update(REAL_CURL=real_curl, TEST_PORT=str(server.server_port))
            result = run()
            assert result.returncode == 42 and source.is_dir(), result
            assert DownloadHandler.attempts == 2
            assert not list((ffmpeg / 'sources').glob('.download.*'))
        finally:
            server.shutdown()
            worker.join()

    # A failed FreeType download can use the alternate release host.
    freetype = ffmpeg / 'sources/freetype-2.14.1'
    freetype_archive = root / 'freetype.tar.xz'
    with tarfile.open(freetype_archive, 'w:xz') as tar:
        tar.add(freetype, arcname=freetype.name)
    shutil.rmtree(freetype)
    log.unlink()
    executable(root / 'bin/curl', '''
printf '%s\n' "${@: -3:1}" >> "$CLI_LOG"
case "${@: -3:1}" in
  https://downloads.sourceforge.net/*) exit 28 ;;
  https://download.savannah.gnu.org/*)
    [[ "$MIRROR_AVAILABLE" == 1 ]] || exit 22
    cp "$FREETYPE_ARCHIVE" "${@: -1}"
    ;;
  *) exit 99 ;;
esac
''')
    env.update(FREETYPE_ARCHIVE=str(freetype_archive), MIRROR_AVAILABLE='0')
    result = run()
    assert result.returncode == 22 and not freetype.exists(), result
    assert not list((ffmpeg / 'sources').glob('.download.*'))
    env['MIRROR_AVAILABLE'] = '1'
    result = run()
    assert result.returncode == 42 and freetype.is_dir(), result
    assert not list((ffmpeg / 'sources').glob('.download.*'))
    assert log.read_text().splitlines() == [
        'https://downloads.sourceforge.net/project/freetype/freetype2/2.14.1/freetype-2.14.1.tar.xz',
        'https://download.savannah.gnu.org/releases/freetype/freetype-2.14.1.tar.xz',
    ] * 2

    # Exercise dav1d's cross-build and FFmpeg's target-only dependency discovery.
    executable(cmake, 'exit 0\n')
    executable(root / 'bin/make', 'exit 0\n')
    executable(root / 'bin/meson', '''
printf '%s\\n' "$@" > "$2.args"
''')
    executable(ffmpeg / 'sources/ffmpeg-9.0.1/configure', '''
prefix=${1#--prefix=}
mkdir -p "$prefix/lib" "$prefix/include"
touch "$prefix/lib/libavcodec.so" "$prefix/include/avcodec.h"
printf '%s\\n' "$@" > "$prefix/configure.args"
printf '%s\\n' "$PKG_CONFIG_PATH" "$PKG_CONFIG_LIBDIR" > "$prefix/pkgconfig.env"
''')
    for name in ('libass-0.17.5', 'libunibreak-7.0'):
        executable(ffmpeg / 'sources' / name / 'configure', """
for arg in "$@"; do
  case "$arg" in --prefix=*) prefix=${arg#--prefix=} ;; esac
done
mkdir -p "$prefix/lib" "$prefix/include/ass"
touch "$prefix/lib/libass.so" "$prefix/include/ass/ass.h"
printf '%s\\n' "$@" > configure.args
printf '%s\\n' "$PKG_CONFIG_PATH" "$PKG_CONFIG_LIBDIR" > pkgconfig.env
printf '%s\\n' "$PKG_CONFIG" "$CFLAGS" "$LDFLAGS" > toolchain.env
""")
    env['PKG_CONFIG_PATH'] = '/host/libraries/must/not/be/used'
    result = run()
    assert result.returncode == 0, result
    for abi, toolchain, cpu in (
        ('x86', 'i686-linux-android', 'x86'),
        ('x86_64', 'x86_64-linux-android', 'x86_64'),
        ('armeabi-v7a', 'armv7a-linux-androideabi', 'arm'),
        ('arm64-v8a', 'aarch64-linux-android', 'aarch64'),
    ):
        cross = (ffmpeg / f'build/dav1d/{abi}.meson').read_text()
        assert f'{toolchain}21-clang' in cross and f"cpu_family = '{cpu}'" in cross
        assert 'needs_exe_wrapper = true' in cross
        args = (ffmpeg / f'build/dav1d/{abi}.args').read_text().splitlines()
        for option in ('--default-library=static', '-Db_staticpic=true',
                       '-Denable_tools=false', '-Denable_tests=false', '--libdir=lib'):
            assert option in args, (abi, option)
        args = (ffmpeg / f'build/{abi}/configure.args').read_text().splitlines()
        for option in ('--enable-libdav1d', '--enable-decoder=libdav1d', '--enable-decoder=vp8',
                       '--enable-decoder=vp9', '--pkg-config-flags=--static',
                       '--enable-decoder=pgssub', '--enable-decoder=dvdsub', '--enable-decoder=dvbsub'):
            assert option in args, (abi, option)
        assert '--enable-libvpx' not in args
        assert f'--x86asmexe={root / "bin/nasm"}' in args
        assert '--disable-postproc' not in args
        if abi == 'x86_64':
            assert '--cpu=x86-64' in args
        assert (ffmpeg / f'build/{abi}/pkgconfig.env').read_text().splitlines() == [
            '', str(ffmpeg / f'build/external/{abi}/lib/pkgconfig')]
        # The shared libass build must retain font discovery and Unicode wrapping.
        args = (ffmpeg / f'build/libass/{abi}/configure.args').read_text().splitlines()
        for option in ('--enable-shared', '--disable-static', '--enable-fontconfig', '--enable-libunibreak'):
            assert option in args, (abi, option)
        assert (ffmpeg / f'build/libass/{abi}/pkgconfig.env').read_text().splitlines() == [
            '', str(ffmpeg / f'build/external/{abi}/lib/pkgconfig')]
        toolchain_env = (ffmpeg / f'build/libass/{abi}/toolchain.env').read_text()
        assert '--static' in toolchain_env and '-fPIC' in toolchain_env
        assert '-Wl,-z,max-page-size=16384' in toolchain_env
        assert (ffmpeg / f'output/lib/{abi}/libass.so').is_file()
        assert (ffmpeg / f'output/include/{abi}/ass/ass.h').is_file()
        for dependency in ('freetype', 'fribidi', 'harfbuzz', 'fontconfig'):
            args = (ffmpeg / f'build/{dependency}/{abi}.args').read_text().splitlines()
            assert '--default-library=static' in args and '-Db_staticpic=true' in args
            assert '--wrap-mode=nodownload' in args and '-Dprefer_static=true' in args
    assert len([f for f in (ffmpeg / 'output/licenses').rglob('*') if f.is_file()]) == 7
    executable(ffmpeg / 'sources/libass-0.17.5/configure', 'exit 44\n')
    assert run().returncode == 44, 'libass configure failures must stop the build'
    executable(root / 'bin/ninja', 'exit 43\n')
    assert run().returncode == 43, 'dav1d build failures must stop the build'

    cmake.unlink()
    env['ANDROID_CLI'] = str(root / 'missing-cli')
    result = run()
    assert result.returncode != 0 and 'Install Android CLI' in result.stderr
    env.pop('ANDROID_HOME')
    env.pop('ANDROID_SDK_ROOT', None)
    result = run()
    assert result.returncode != 0 and 'Set ANDROID_HOME' in result.stderr

print('Setup checks passed')
