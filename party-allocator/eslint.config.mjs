import js from "@eslint/js";
import typescriptEslint from "@typescript-eslint/eslint-plugin";

export default [
  js.configs.recommended,
  ...typescriptEslint.configs["flat/recommended"],
  {
    rules: {
      curly: ["error"],
      "@typescript-eslint/no-explicit-any": "off",
      "@typescript-eslint/explicit-module-boundary-types": "warn",
    },
  },
];
