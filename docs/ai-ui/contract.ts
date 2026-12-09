// 设计契约。可序列化为 JSON；字段名和类型同时适用于 Java DTO。
export type Id = string;
export type Tone = 'neutral' | 'info' | 'success' | 'warning' | 'error';
export type Value = string | number | boolean | null;
export type Input = Value | string[];
export type Values = Record<string, Input>;

export interface Option {
  value: string; label: string; description?: string;
}
type FieldBase = { key: string; label: string; required?: boolean; readOnly?: boolean };
export type Field = FieldBase & (
  | { kind: 'text' | 'textarea' | 'tel'; maxLength?: number }
  | { kind: 'number'; min?: number; max?: number }
  | { kind: 'date' | 'boolean' }
  | { kind: 'select'; options: Option[]; multiple?: boolean; appearance?: 'rows' | 'dropdown' | 'chips' }
);
export type Action = { id: Id; label: string; style?: 'primary' | 'secondary' | 'danger' } & (
  | { kind: 'command'; handle: string; formIds?: Id[]; expiresAt?: string; disabledReason?: string }
  | { kind: 'navigate'; routeKey: string; params: Record<string,string> }
  | { kind: 'compose'; text: string }
);
type Part = { id: Id; fallback: string };
export type Column = { key: string; label: string; format?: 'text' | 'count' | 'money' | 'date' | 'datetime'; currency?: string; precision?: number };
export type Row = { id: Id; cells: Record<string, Value>; details?: Fact[]; actionIds?: Id[] };
export type Fact = { label: string; value: string; previous?: string };
export type Leaf = Part & (
  | { type: 'text'; text: string; format?: 'plain' | 'markdown' }
  | { type: 'status'; tone: Tone; title: string; detail?: string }
  | { type: 'facts'; items: Fact[] }
  | { type: 'records'; columns: Column[]; rows: Row[]; emptyText: string; moreActionId?: Id }
  | { type: 'form'; fields: Field[]; values: Values; errors?: Record<string,string>; selectActionId?: Id }
  | { type: 'actions'; actionIds: Id[] }
);
export type Block = Leaf | (Part & { type: 'group'; title?: string; children: Leaf[] });
export interface Message {
  schemaVersion: 1; id: Id; conversationId: Id; taskId?: Id; runId?: Id;
  role: 'assistant' | 'user' | 'system'; revision: number; createdAt: string;
  blocks: Block[]; actions: Action[];
}
export interface SendText {
  clientMessageId: Id; text: string;
  replyTo?: { messageId: Id; revision: number; blockId?: Id };
}
export interface Submit {
  clientActionId: Id; messageId: Id; revision: number; actionId: Id; handle: string;
  inputs: Record<Id, Values>; // 第一层为 formId，第二层为字段 key。
}
export interface Accepted {
  runId: Id; taskId?: Id; messageId?: Id;
}
export interface Snapshot {
  messages: Message[]; activeRunId: Id | null; lastEventId: string | null;
}
type StreamMeta = { schemaVersion: 1; runId: Id; seq: number };
export type StreamEvent = StreamMeta & (
  | { type: 'message.snapshot'; message: Message }
  | { type: 'text.delta'; messageId: Id; blockId: Id; revision: number; append: string }
  | { type: 'run.end'; outcome: 'waiting' | 'completed' | 'stopped' | 'failed'; taskId?: Id }
);
export interface Problem {
  reason: 'invalid_input' | 'stale_view' | 'expired_action' | 'run_busy' | 'forbidden' | 'not_found';
  fieldErrors?: Record<Id, Record<string,string>>; latest?: Message; activeRunId?: Id;
}
