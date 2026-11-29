export function resolveNavigationPath(pathname: string, paths: readonly string[]): string {
  if (paths.includes(pathname)) return pathname;
  return (
    paths
      .filter((path) => path !== '/dashboard' && pathname.startsWith(`${path}/`))
      .sort((left, right) => right.length - left.length)[0] ?? pathname
  );
}
