declare const cast: {
  start: (cb: (data: ArrayBuffer, status: number) => void) => number;
  stop: () => void;
  addresses: () => string;
  code: () => string;
};
export default cast;
