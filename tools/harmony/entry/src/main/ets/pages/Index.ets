import { socket } from '@kit.NetworkKit';
import { BusinessError, deviceInfo } from '@kit.BasicServicesKit';
import cast from 'libcast.so';
import { KEY, CERT, PIN } from '../LocalTls';

@Entry
@Component
struct Index {
  @State message: string = '打开个人热点，让车机加入。仅在自己的热点上使用。';
  @State ips: string = '';
  @State pin: string = '';
  @State ready: boolean = false;
  @State sharing: boolean = false;
  @State waiting: boolean = false;
  private server?: socket.TLSSocketServer;
  private peer?: socket.TLSSocketConnection;
  private queue: Array<ArrayBuffer> = [];
  private timer: number = -1;
  private started: boolean = false;

  aboutToAppear(): void { this.ips = cast.addresses(); }
  aboutToDisappear(): void { this.end('已停止'); }

  private end(reason: string): void {
    clearTimeout(this.timer);
    this.waiting = false;
    this.ready = false;
    this.sharing = false;
    this.pin = '';
    this.queue = [];
    const old = this.peer;
    this.peer = undefined;
    if (old) old.close().catch(() => {});
    if (this.server && deviceInfo.sdkApiVersion >= 20) {
      const srv = this.server;
      this.server = undefined;
      this.started = false;
      srv.close().catch(() => {});
    }
    cast.stop();
    this.message = reason;
  }

  private accept(conn: socket.TLSSocketConnection): void {
    if (!this.waiting || this.peer) {
      conn.close().catch(() => {});
      return;
    }
    this.peer = conn;
    this.message = '已收到车机连接，正在核对连接码';
    let input = '';
    conn.on('close', () => {
      if (this.peer === conn) this.end('车机已断开');
    });
    conn.on('error', (err: BusinessError) => {
      if (this.peer === conn) this.end('连接错误 ' + err.code);
    });
    conn.on('message', (msg: socket.SocketMessageInfo) => {
      if (this.peer !== conn || !this.waiting) return;
      const remote = msg.remoteInfo.address.replace('::ffff:', '');
      if (!/^(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.)/.test(remote)) {
        this.end('请让两端接入同一私有网络');
        return;
      }
      const bytes = new Uint8Array(msg.message);
      if (bytes.length + input.length > 10) {
        this.end('验证失败，请重新连接');
        return;
      }
      for (let i = 0; i < bytes.length; i++) input += String.fromCharCode(bytes[i]);
      if (input.length < 10) return;
      if (input !== 'OHC1' + this.pin) {
        this.end('连接码不匹配，请重新连接');
        return;
      }
      this.waiting = false;
      this.ready = true;
      this.pin = '';
      clearTimeout(this.timer);
      this.message = '车机已连接。确认周围环境适合共享后再开始。';
      conn.send('OHC1').catch(() => {
        if (this.peer === conn) this.end('车机已断开');
      });
    });
  }

  private async listen(): Promise<void> {
    if (this.waiting || this.ready || this.sharing) return;
    this.waiting = true;
    this.message = '正在开启本地连接…';
    this.ips = cast.addresses();
    try {
      if (!this.started) {
        const server = socket.constructTLSSocketServerInstance();
        this.server = server;
        server.on('connect', (conn: socket.TLSSocketConnection) => this.accept(conn));
        server.on('error', (err: BusinessError) => {
          if (this.server === server) this.end('热点监听异常 ' + err.code);
        });
        await server.listen({ address: { address: '0.0.0.0', port: 39862, family: 1 },
          secureOptions: { key: KEY, cert: CERT, isBidirectionalAuthentication: false } });
        if (this.server !== server) return;
        this.started = true;
      }
      if (!this.waiting) return;
      this.pin = cast.code();
      this.message = '车机点「鸿蒙直投」，填写热点地址、设备指纹和连接码。';
      this.timer = setTimeout(() => this.end('等待超时，请重试'), 180000);
    } catch (e) {
      this.end('开启失败 ' + (e as BusinessError).code + ' ' + (e as BusinessError).message);
    }
  }

  private async drain(conn: socket.TLSSocketConnection): Promise<void> {
    try {
      while (this.peer === conn && this.queue.length > 0) {
        const data = this.queue[0];
        for (let at = 0; at < data.byteLength && this.peer === conn; at += 32768) {
          await conn.send(data.slice(at, Math.min(data.byteLength, at + 32768)));
        }
        if (this.peer === conn) this.queue.shift();
      }
    } catch (e) {
      if (this.peer === conn) this.end('画面发送失败 ' + (e as BusinessError).code);
    }
  }

  private share(): void {
    const conn = this.peer;
    if (!conn || !this.ready || this.sharing) return;
    this.sharing = true;
    this.message = '请确认系统屏幕共享提示';
    const result = cast.start((data: ArrayBuffer, status: number) => {
      if (this.peer !== conn) return;
      if (status === 100) this.message = '正在共享屏幕 · 仅画面';
      if (status < 0 || (status >= 101 && status <= 104) || status === 110) {
        this.end('屏幕共享已结束 · 状态 ' + status);
        return;
      }
      if (status !== 0 || data.byteLength === 0) return;
      if (this.queue.length >= 24) {
        this.end('网络发送积压，请检查热点后重新连接');
        return;
      }
      this.queue.push(data);
      if (this.queue.length === 1) this.drain(conn);
    });
    if (result !== 0) this.end('初始化失败 · 步骤 ' + result);
  }

  build() {
    Scroll() {
      Column({ space: 16 }) {
        Text('OpenHC  /  鸿蒙直投').fontSize(27).fontWeight(FontWeight.Bold).fontColor('#10324B')
        Text(this.message).fontSize(18).lineHeight(28).fontColor('#21495A').width('100%')
        Text('本机地址\n' + (this.ips.trim() || '未读到地址，请检查热点设置')).fontSize(17).width('100%')
        if (this.pin.length > 0) {
          Text('设备指纹 · 首次填写\n' + PIN.substring(0, 10) + ' ' + PIN.substring(10)).width('100%').fontSize(18)
          Text('连接码  ' + this.pin).fontWeight(FontWeight.Bold).fontSize(28).fontColor('#00685C')
        }
        if (!this.ready && !this.waiting) {
          Button('等待车机连接').width('100%').onClick(() => { this.listen(); })
        }
        if (this.ready && !this.sharing) {
          Button('开始共享屏幕').width('100%').onClick(() => this.share())
        }
        if (this.ready || this.waiting) {
          Button('停止并断开').width('100%').backgroundColor('#A03629').onClick(() => this.end('已停止'))
        }
        Text('屏幕内容可能包含私人信息。请开启系统屏幕隐私保护，停车时操作。画面仅传给已连接的车机，不录制声音。')
          .fontSize(15).lineHeight(24).fontColor('#4D626E')
      }.width('100%').padding({ left: 26, right: 26, top: 60, bottom: 48 })
    }.width('100%').height('100%').backgroundColor('#F1F7FA')
  }
}
