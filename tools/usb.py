"""Rebuild shared ARM64 USB resources using verified inputs, never a user's backup."""
from pathlib import Path, PurePosixPath
import gzip, hashlib, io, tarfile, shutil
tools = Path(__file__).resolve().parent
base = tools.parent
out = base / 'app/src/main/resources/usb'
out.mkdir(exist_ok=True)
def digest(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()

def verified(name, sha):
    f = base/'build'/name
    if digest(f) != sha: raise ValueError(name)
    return tarfile.open(f)

# https://bin.entware.net/aarch64-k3.10/installer/aarch64-installer.tar.gz
ent = verified("ent.tar.gz", "a34c04cca5b5da3d8b7f8fa6e2a20f9e9f78b68157129da8754e117b08bcc287")
# https://github.com/jameszeroX/XKeen/releases/latest/download/xkeen.tar.gz (2.2)
xk = verified("xkeen.tar.gz", "d449f4837ea46027bf64060603bd97e6f00f6ba7f0266fdf3371f0cf12089843")
raw = io.BytesIO()
with tarfile.open(fileobj=raw, mode='w', format=tarfile.USTAR_FORMAT) as dest:
    seed = tarfile.TarInfo('xkeen.seed')
    seed.size = 106
    seed.mode = 0o600
    dest.addfile(seed,io.BytesIO(b'!'*106))
    # The NDMS extractor needs every parent directory before its children.
    # The upstream XKeen tar contains only files, with no directory entries.
    written = {'xkeen.seed': False}
    for origin, prefix in ((ent,''),(xk,'sbin/')):
        for item in origin:
            data = origin.extractfile(item).read() if item.isfile() else None
            if item.name == 'bin/install':
                for needle, file in [(b'/opt/etc/init.d/S51dropbear start','usb-password.sh'),(b'rm "$0"', 'usb-finish.sh')]:
                    if data.count(needle) != 1: raise ValueError(file)
                    data = data.replace(needle,(tools/file).read_bytes()+b'\n'+needle)
                data = data.replace("пароль - keenetic".encode(), "пароль из мастера XKeen".encode())
                data = b'echo ENTWARE_INSTALLING > /opt/xkeen-usb.status\n' + data
                item.size = len(data)
            item.name = prefix + item.name
            path = PurePosixPath(item.name)
            if path.is_absolute() or '..' in path.parts or str(path) in written:
                raise ValueError(item.name)
            for parent in reversed(path.parents):
                if parent == PurePosixPath('.'):
                    continue
                name = str(parent)
                if name in written:
                    if not written[name]:
                        raise ValueError(name)
                    continue
                directory = tarfile.TarInfo(name)
                directory.type = tarfile.DIRTYPE
                directory.mode = 0o755
                directory.mtime = item.mtime
                dest.addfile(directory)
                written[name] = True
            written[str(path)] = item.isdir()
            if item.name == 'sbin/xkeen': item.mode = 0o755
            dest.addfile(item,io.BytesIO(data) if data is not None else None)
(out/'clean.tar.gz').write_bytes(gzip.compress(raw.getvalue(),mtime=0))
profiles = base.parent/'xkeen-usb/Resources/Dist'
for name in ('auto-list','auto-youtube','v2-list','v2-youtube'):
    f = profiles/(name+'.tar.gz')
    if digest(f) != Path(str(f)+'.sha256').read_text().split()[0]: raise ValueError(name)
    shutil.copyfile(f,out/f.name)
(out/'SHA256SUMS').write_text(''.join(digest(p)+'  '+p.name+'\n' for p in sorted(out.glob('*.tar.gz'))))
