// 设计契约。可序列化为 JSON；字段名和类型同时适用于 Java DTO。
export type Id = string;
export type Tone = 'neutral' | 'info' | 'success' | 'warning' | 'error';
export type Value = string | number | boolean | null;
export type Input = Value | string[];
export type Values = Record<string, Input>;

export interface Option {
  value: string;
  label: string;
  description?: string;
}
export type IconKey =
  | 'plan'
  | 'schedule'
  | 'customer'
  | 'employee'
  | 'follow'
  | 'approval'
  | 'favorite'
  | 'unfavorite'
  | 'filter'
  | 'edit'
  | 'delete'
  | 'add'
  | 'success'
  | 'warning'
  | 'error'
  | 'clock'
  | 'detail'
  | 'chart';
export type Decoration = {
  icon?: IconKey;
  iconPosition?: 'start' | 'end';
  iconTone?: Tone;
};
export type Condition = {
  formId: Id;
  field: string;
  operator: 'eq' | 'ne' | 'in' | 'empty' | 'notEmpty';
  value?: Input;
};
type FieldBase = {
  key: string;
  label: string;
  required?: boolean;
  readOnly?: boolean;
};
export type Field = FieldBase &
  (
    | { kind: 'text' | 'textarea' | 'tel'; maxLength?: number }
    | { kind: 'number'; min?: number; max?: number }
    | { kind: 'date' | 'datetime' | 'boolean'; appearance?: 'checkbox' }
    | {
        kind: 'select';
        options: Option[];
        multiple?: boolean;
        appearance?: 'rows' | 'dropdown' | 'chips' | 'segmented';
      }
  );
export type Action = Decoration & {
  id: Id;
  label: string;
  style?: 'primary' | 'secondary' | 'danger' | 'link';
  confirm?: {
    title: string;
    content: string;
    okText: string;
    cancelText: string;
    tone: Tone;
  };
  update?: 'replace' | 'append';
} & (
    | {
        kind: 'command';
        handle: string;
        formIds?: Id[];
        expiresAt?: string;
        disabledReason?: string;
      }
    | { kind: 'navigate'; routeKey: string; params: Record<string, string> }
    | { kind: 'local'; target: Id; operation: 'toggle' | 'copy' }
    | { kind: 'compose'; text: string }
  );
type Part = Decoration & { id: Id; fallback: string; visibleWhen?: Condition };
export type Format =
  | 'text'
  | 'count'
  | 'date'
  | 'datetime'
  | 'money'
  | 'percent'
  | 'progress'
  | 'boolean'
  | 'status'
  | 'tag';
export type Tag = Decoration & { label: string; tone?: Tone; actionId?: Id };
export type Column = {
  key: string;
  label: string;
  format?: Format;
  currency?: string;
  precision?: number;
};
export type Row = Decoration & {
  title?: string;
  description?: string;
  tags?: Tag[];
  id: Id;
  cells: Record<string, Value>;
  details?: Fact[];
  actionIds?: Id[];
};
export type Fact = Decoration & {
  label: string;
  value: Value;
  displayValue?: string;
  format?: Format;
  tone?: Tone;
  previous?: string;
};
export type Leaf = Part &
  (
    | {
        type: 'steps';
        items: string[];
        completed: number;
        state: 'waiting' | 'editing' | 'review' | 'done' | 'cancelled';
      }
    | { type: 'heading'; title: string; subtitle?: string }
    | { type: 'tags'; items: Tag[] }
    | { type: 'metrics'; items: (Tag & { value: number })[] }
    | {
        type: 'progress';
        current: number;
        total: number;
        title: string;
        description?: string;
        appearance: 'circle' | 'line';
      }
    | { type: 'divider' }
    | { type: 'notice' | 'empty'; title: string; tone?: Tone }
    | { type: 'text'; text: string; format?: 'plain' | 'markdown' }
    | { type: 'status'; tone: Tone; title: string; detail?: string }
    | { type: 'facts'; items: Fact[] }
    | {
        type: 'records';
        appearance?: 'table' | 'list' | 'compact' | 'editable' | 'card';
        columns: Column[];
        rows: Row[];
        previewRows?: number;
        emptyText: string;
        moreActionId?: Id;
      }
    | {
        type: 'form';
        fields: Field[];
        values: Values;
        errors?: Record<string, string>;
        selectActionId?: Id;
      }
    | { type: 'actions'; actionIds: Id[] }
  );
export type Block =
  | Leaf
  | (Part & {
      type: 'group';
      layout?: 'grid' | 'row' | 'column';
      collapsible?: boolean;
      title?: string;
      children: Leaf[];
    });
export interface Message {
  lifecycle?: {
    status:
      | 'EDITING'
      | 'REVIEW'
      | 'EXPIRED'
      | 'STALE'
      | 'PAUSED'
      | 'PROCESSING'
      | 'COMPLETED'
      | 'CANCELLED'
      | 'FORBIDDEN';
    recoverable: boolean;
    recoveryHandle: string;
    serverTime?: string;
    expiresAt?: string;
    revision: number;
    reason?: string;
    values?: Record<string, Values>;
  };
  schemaVersion: 1;
  replaces?: Id;
  card?: { title: string; intent: 'operation' | 'query' };
  id: Id;
  conversationId: Id;
  taskId?: Id;
  runId?: Id;
  role: 'assistant' | 'user' | 'system';
  revision: number;
  createdAt: string;
  blocks: Block[];
  actions: Action[];
}
export interface SendText {
  clientMessageId: Id;
  text: string;
  replyTo?: { messageId: Id; revision: number; blockId?: Id };
}
export interface Submit {
  clientActionId: Id;
  messageId: Id;
  revision: number;
  actionId: Id;
  handle: string;
  inputs: Record<Id, Values>; // 第一层为 formId，第二层为字段 key。
}
export interface Accepted {
  runId: Id;
  taskId?: Id;
  messageId?: Id;
}
export interface Snapshot {
  messages: Message[];
  activeRunId: Id | null;
  lastEventId: string | null;
}
type StreamMeta = { schemaVersion: 1; runId: Id; seq: number };
export type StreamEvent =
  | {
      schemaVersion: 1;
      runId: Id;
      type: 'run.progress';
      label: string;
      phase?: 'understand' | 'query' | 'preview';
    }
  | (StreamMeta &
      (
        | { type: 'message.snapshot'; message: Message }
        | {
            type: 'text.delta';
            messageId: Id;
            blockId: Id;
            revision: number;
            append: string;
          }
        | {
            type: 'run.end';
            outcome: 'waiting' | 'completed' | 'stopped' | 'failed';
            taskId?: Id;
          }
      ));
export interface Problem {
  reason:
    | 'invalid_input'
    | 'stale_view'
    | 'expired_action'
    | 'run_busy'
    | 'forbidden'
    | 'not_found';
  fieldErrors?: Record<Id, Record<string, string>>;
  latest?: Message;
  activeRunId?: Id;
}
