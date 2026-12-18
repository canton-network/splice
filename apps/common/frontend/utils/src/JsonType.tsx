// Copyright © Splice contributors
export type JSONValue = string | number | boolean | JSONObject | JSONArray | null;

export interface JSONObject {
  [x: string]: JSONValue;
}

// eslint-disable-next-line  @typescript-eslint/no-empty-object-type
interface JSONArray extends Array<JSONValue> {}
