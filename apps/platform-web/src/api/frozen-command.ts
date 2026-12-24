import { useState } from 'react';
import { PlatformApiError } from './client';

type FrozenCommand = { payload: string; key: string };

// 请求可能包含用户消息或配置，只在内存中保留每个表单最后一次未确认的提交
const unresolved = new Map<string, FrozenCommand>();

/**
 * 识别尚未进入业务处理就被拒绝的鉴权请求，供重试和错误提示共用
 * @param error 接口抛出的异常，可能没有 HTTP 响应
 * @returns 仅在身份认证失败或没有权限时返回 true
 */
export function isAccessDenied(error: unknown): error is PlatformApiError & { status: 401 | 403 } {
  return error instanceof PlatformApiError && (error.status === 401 || error.status === 403);
}

/**
 * 保留待确认的请求，重试时同时复用原始内容和幂等键
 * @param scope 非空的表单标识，不同资源必须分开保存
 * @returns 待确认的输入、请求标识、确认方法以及支持主动新建的提交方法
 */
export function useFrozenCommand<T>(scope: string): {
  snapshot: T | undefined;
  requestId: string | undefined;
  confirm: () => void;
  execute: <R>(input: T, send: (input: T, key: string) => Promise<R>, intent?: 'resume' | 'new') => Promise<R>;
} {
  const [saved, setSaved] = useState(() => unresolved.get(scope));

  /**
   * 只清理匹配的请求，防止旧响应或轮询结果覆盖新提交
   * @param command 已确认受理或明确拒绝的请求
   * @returns 无返回值
   */
  function release(command: FrozenCommand): void {
    if (unresolved.get(scope) === command) unresolved.delete(scope);
    setSaved(current => current === command ? undefined : current);
  }

  return {
    snapshot: saved ? JSON.parse(saved.payload) as T : undefined,
    requestId: saved?.key,
    /** 轮询确认当前请求已受理后释放快照，无参数和返回值 */
    confirm: () => { if (saved) release(saved); },
    /**
     * 发送请求并在结果未知时保留重试所需的信息
     * @param input 可序列化的提交内容
     * @param send 使用原始请求和幂等键调用接口
     * @param intent 显式 resume 在鉴权失败时保留上次未确认的请求，new 主动替换，省略时沿用原表单规则
     * @returns 服务端响应，请求异常原样抛出
     */
    execute: async (input, send, intent) => {
      // 返回页面后，原组件可能刚收到成功响应；显式重试仍须使用页面展示的请求身份
      const previous = unresolved.get(scope) ?? (intent === 'resume' ? saved : undefined);
      // 只能替换本次渲染看到的快照，避免按钮禁用生效前的连续提交生成多个键
      const replace = intent === 'new' && previous === saved;
      const command = previous && !replace ? previous : { payload: JSON.stringify(input), key: crypto.randomUUID() };
      unresolved.set(scope, command);
      setSaved(command);
      try {
        const result = await send(JSON.parse(command.payload) as T, command.key);
        release(command);
        return result;
      } catch (error) {
        // 网络中断、超时、限流和服务端异常时，仍无法确定本次提交结果
        const rejected = error instanceof PlatformApiError && error.status >= 400 && error.status < 500
          && error.status !== 408 && error.status !== 429;
        // 鉴权失败只能否定这次重试，不能否定上次提交。首次被拒和主动另发仍可释放本次快照
        const deniedRetry = intent === 'resume' && command === previous && isAccessDenied(error);
        if (rejected && !deniedRetry) {
          release(command);
        }
        throw error;
      }
    },
  };
}
