"""Generate a local TLS identity for a private test build. Never distribute the resulting HAP."""
import datetime
from pathlib import Path
import json
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa

dest = Path(__file__).parent / 'entry/src/main/ets/LocalTls.ets'
if dest.exists():
    raise SystemExit("Existing TLS identity kept")
key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, 'OpenHC Local Cast')])
now = datetime.datetime.now(datetime.timezone.utc)
cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
        .public_key(key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=730)).sign(key, hashes.SHA256()))
pem = serialization.Encoding.PEM
items = {
    'CERT': cert.public_bytes(pem).decode(),
    'KEY': key.private_bytes(pem, serialization.PrivateFormat.TraditionalOpenSSL,
                             serialization.NoEncryption()).decode(),
    'PIN': str(int.from_bytes(cert.fingerprint(hashes.SHA256()), 'big') % 10**20).zfill(20)
}
dest.write_text(''.join('export const %s: string = %s;\n' % (k, json.dumps(v)) for k, v in items.items()),
                encoding='utf8')
