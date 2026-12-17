import { UIAbility } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import cast from 'libcast.so';

export default class EntryAbility extends UIAbility {
  onWindowStageCreate(stage: window.WindowStage): void {
    stage.loadContent('pages/Index', (err) => {
      if (err.code) console.error('OpenHC page load failed: ' + err.code);
    });
  }
  onDestroy(): void { cast.stop(); }
}
