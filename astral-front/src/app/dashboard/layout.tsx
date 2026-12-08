'use client';

import { Fragment, useEffect, useState, useRef, useMemo, type ReactNode } from 'react';
import { useRouter, usePathname } from 'next/navigation';
import {
  LayoutDashboard,
  Wrench,
  PlugZap,
  LogOut,
  FileText,
  User,
  PanelLeftClose,
  PanelLeftOpen,
  Menu,
  X,
  RotateCw,
  MoreHorizontal,
  XCircle,
  Settings,
  Users,
  BookText,
  ShieldCheck,
  KeyRound,
  Table2,
  BarChart3,
  Blocks,
  Headphones,
  Mail,
  Shield,
  Lock,
  PieChart,
  Inbox,
  BellRing,
  Search,
  Sun,
  Moon,
  ChevronDown,
  Bot,
  MessageSquare,
  BookOpen,
  CalendarClock,
  CalendarCheck,
} from 'lucide-react';

import { useAuth } from '@/context/AuthContext';
import { useTheme } from '../providers';
import { getNavExtensions, type NavExtension } from '@/api/plugin';
import { menuApi, SysMenu } from '@/api/menu';
import { initStatTracker, trackPage } from '@/lib/statTracker';
import { hasPermissionIn, QT_PERMISSIONS } from '@/lib/perm';
import NoticeBell from '@/components/NoticeBell';
import { BrandLockup, BrandMark } from '@/components/brand';
import { cn } from '@/lib/utils';
import { resolveNavigationPath } from '@/lib/navigation-path';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import {
  Breadcrumb,
  BreadcrumbItem,
  BreadcrumbList,
  BreadcrumbPage,
  BreadcrumbSeparator,
} from '@/components/ui/breadcrumb';
import { Tooltip, TooltipTrigger, TooltipContent } from '@/components/ui/tooltip';

/** 分组节点 key 前缀：分组本身不是路由，点击不应导航 */
const GROUP_KEY_PREFIX = '/dashboard/group/';

/** 图标名称到组件的映射（后端菜单表 / 插件导航扩展都以字符串存图标名） */
const iconMap: Record<string, ReactNode> = {
  CalendarClock: <CalendarClock />,
  CalendarCheck: <CalendarCheck />,
  DashboardOutlined: <LayoutDashboard />,
  ToolOutlined: <Wrench />,
  ApiOutlined: <PlugZap />,
  FileTextOutlined: <FileText />,
  SettingOutlined: <Settings />,
  TeamOutlined: <Users />,
  BookOutlined: <BookText />,
  SafetyOutlined: <Shield />,
  SafetyCertificateOutlined: <ShieldCheck />,
  LockOutlined: <Lock />,
  KeyOutlined: <KeyRound />,
  TableOutlined: <Table2 />,
  BarChartOutlined: <BarChart3 />,
  PieChartOutlined: <PieChart />,
  BlockOutlined: <Blocks />,
  MailOutlined: <Mail />,
  InboxOutlined: <Inbox />,
  BellOutlined: <BellRing />,
  MenuOutlined: <Menu />,
  CustomerServiceOutlined: <Headphones />,
  SearchOutlined: <Search />,
  SunOutlined: <Sun />,
  MoonOutlined: <Moon />,
  AppstoreOutlined: <Blocks />,
  AppstoreAddOutlined: <Blocks />,
  RobotOutlined: <Bot />,
  MessageOutlined: <MessageSquare />,
  ReadOutlined: <BookOpen />,
};

/**
 * 按路由路径覆盖图标的兜底表。
 * 后端 sys_menu 把语义相近的页面登记成同一图标（如「角色权限」和「权限管理」都是 SafetyOutlined），
 * 菜单里两个入口长得完全一样会破坏可辨识性。前端无法区分同名图标属于哪个页面，
 * 只能按路径覆盖。彻底修复需改后端 sys_menu.icon 数据。
 */
const PATH_ICON_OVERRIDE: Record<string, ReactNode> = {
  '/dashboard/system/role': <ShieldCheck />,
  '/dashboard/system/permission': <Lock />,
  '/dashboard/system/message/statistics': <PieChart />,
};

/** 解析菜单图标：路径覆盖 > 图标名映射 > 兜底 */
const iconFor = (
  path: string | undefined,
  iconName: string | undefined,
  fallback: ReactNode = null,
): ReactNode => {
  if (path && PATH_ICON_OVERRIDE[path]) return PATH_ICON_OVERRIDE[path];
  if (iconName && iconMap[iconName]) return iconMap[iconName];
  return fallback;
};

/** 按插件声明排序（sort 缺省按 0） */
const byPluginSort = (a: { sort?: number }, b: { sort?: number }) => (a.sort ?? 0) - (b.sort ?? 0);

/**
 * 把插件导航项按 `NavItem.parentPath` 挂到菜单树对应父节点：
 * - parentPath 命中现有节点（逐层按 key 找）→ 作为该节点 children，同级按 sort 排序；
 * - parentPath 为空或**父节点不存在** → 作为顶层叶子追加（按 sort 排序）。
 *
 * 嵌套与否完全由插件自己声明（`NavItem.pluginPage(...)` 即挂在「插件管理」下的二级菜单），
 * 「插件管理」目录及其同名管理页面由宿主菜单提供，插件只声明自己的业务入口。
 * 第二条兜底很重要：用户没有 `admin:plugin:view` 时看不到「插件管理」本身，
 * 此时他有权访问的插件页会退到顶层展示，而不是从侧边栏消失。
 */
const attachPluginNav = (items: MenuItemModel[], navItems: NavExtension[]): void => {
  const parents = new Map<string, MenuItemModel>();
  const walk = (nodes: MenuItemModel[]) => {
    for (const n of nodes) {
      if (n.key) parents.set(n.key, n);
      if (n.children && n.children.length > 0) walk(n.children);
    }
  };
  walk(items);
  const tops: MenuItemModel[] = [];
  for (const n of [...navItems].sort(byPluginSort)) {
    if (parents.has(n.path)) continue;
    const child: MenuItemModel = {
      key: n.path,
      label: n.label,
      icon: iconFor(n.path, n.icon, <Blocks />),
      sort: n.sort ?? 0,
    };
    parents.set(n.path, child);
    if (n.parentPath) {
      const parent = parents.get(n.parentPath);
      if (parent) {
        if (!parent.children) parent.children = [];
        parent.children.push(child);
        parent.children.sort(byPluginSort);
        continue;
      }
    }
    tops.push(child);
  }
  items.push(...tops);
};

/** 标签页项接口 */
interface TabItem {
  /** 标签页唯一标识（路由路径） */
  key: string;
  /** 标签页显示名称 */
  label: string;
  /** 标签页图标 */
  icon: ReactNode;
}

/** 菜单分组标识（后端菜单树不可用时的兜底数据源使用） */
type MenuGroup = 'overview' | 'system' | 'ops' | 'plugin';

/** 菜单项渲染模型（antd Menu items 结构的等价物） */
interface MenuItemModel {
  key: string;
  label: string;
  icon?: ReactNode;
  disabled?: boolean;
  /** 插件导航项的排序权重（NavItem.sort），用于同级排序 */
  sort?: number;
  children?: MenuItemModel[];
}

/**
 * 将后端菜单树转换为侧边栏菜单项格式，并按传入权限过滤。
 * 模块级纯函数：写在组件内会被 useMemo 闭包捕获，依赖数组漏掉权限时
 * 用的就是过期闭包，这里把权限显式作为参数传入。
 */
const buildMenuItemsFromTree = (tree: SysMenu[], userPermissions: string[]): MenuItemModel[] => {
  const result: MenuItemModel[] = [];
  for (const node of tree) {
    if (node.visible === 0) continue;
    if (!hasPermissionIn(userPermissions, node.permission)) continue;
    const hasChildren = !!(node.children && node.children.length > 0);
    // 无 path 的节点不能导航到 /menu-<id> 这种不存在的路由：
    // - 有子菜单的作为分组（展开即可，不跳转）
    // - 叶子节点则禁用，避免点击 404
    const item: MenuItemModel = {
      key: node.path || `menu-group-${node.id}`,
      icon: iconFor(node.path, node.icon),
      label: node.name,
      disabled: !node.path && !hasChildren,
    };
    if (hasChildren) {
      const children = buildMenuItemsFromTree(node.children || [], userPermissions);
      if (children.length > 0) item.children = children;
    }
    result.push(item);
  }
  return result;
};

/** 从后端菜单构建扁平标签列表（按 path 去重）；权限同样由参数传入 */
const buildFlatTabItems = (
  tree: SysMenu[],
  userPermissions: string[],
  seenKeys?: Set<string>,
): TabItem[] => {
  const seen = seenKeys ?? new Set<string>();
  const result: TabItem[] = [];
  for (const node of tree) {
    if (node.visible === 0) continue;
    if (!hasPermissionIn(userPermissions, node.permission)) continue;
    if (node.path && !node.path.startsWith(GROUP_KEY_PREFIX)) {
      if (seen.has(node.path)) continue;
      seen.add(node.path);
      result.push({
        key: node.path,
        icon: iconFor(node.path, node.icon),
        label: node.name,
      });
    }
    if (node.children) result.push(...buildFlatTabItems(node.children, userPermissions, seen));
  }
  return result;
};

/**
 * 侧边栏菜单配置：定义所有可访问的页面及其图标、名称、所属业务域
 * 约束：同一图标不允许在菜单里重复出现——语义相近的页面必须配不同图标，
 * 否则用户在菜单里只能靠位置而不是语义区分入口
 */
const menuConfig: {
  key: string;
  icon: ReactNode;
  label: string;
  permission?: string;
  group: MenuGroup;
}[] = [
  {
    key: '/dashboard',
    icon: <LayoutDashboard />,
    label: '仪表盘',
    group: 'overview',
  },
  {
    key: '/dashboard/statistics',
    icon: <BarChart3 />,
    label: '数据统计',
    permission: 'admin:statistics:view',
    group: 'overview',
  },
  {
    key: '/dashboard/system/user',
    icon: <Users />,
    label: '用户管理',
    permission: 'admin:system:user:view',
    group: 'system',
  },
  {
    key: '/dashboard/system/role',
    icon: <ShieldCheck />,
    label: '角色权限',
    permission: 'admin:system:role:view',
    group: 'system',
  },
  {
    key: '/dashboard/system/permission',
    icon: <Lock />,
    label: '权限管理',
    permission: 'admin:system:permission:view',
    group: 'system',
  },
  {
    key: '/dashboard/system/dict',
    icon: <BookText />,
    label: '数据字典',
    permission: 'admin:system:dict:view',
    group: 'system',
  },
  {
    key: '/dashboard/system/config',
    icon: <Settings />,
    label: '系统配置',
    permission: 'admin:system:config:view',
    group: 'system',
  },
  {
    key: '/dashboard/system/token',
    icon: <KeyRound />,
    label: 'Token管理',
    permission: 'admin:system:token:view',
    group: 'system',
  },
  {
    key: '/dashboard/system/table-schema',
    icon: <Table2 />,
    label: '表结构管理',
    permission: 'admin:system:schema:view',
    group: 'system',
  },
  {
    key: '/dashboard/system/mail',
    icon: <Mail />,
    label: '邮箱管理',
    permission: 'admin:system:mail:view',
    group: 'system',
  },
  {
    key: '/dashboard/system/message/statistics',
    icon: <PieChart />,
    label: '消息统计',
    permission: 'admin:system:mail:statistics:view',
    group: 'system',
  },
  {
    key: '/dashboard/log',
    icon: <FileText />,
    label: '日志管理',
    permission: 'admin:log:view',
    group: 'ops',
  },
  {
    key: '/dashboard/plugin',
    icon: <PlugZap />,
    label: '插件管理',
    permission: 'admin:plugin:view',
    group: 'plugin',
  },
];

/** 分组元信息：分组 key（非路由）、图标、名称、展示顺序 */
const MENU_GROUPS: Array<{
  group: MenuGroup;
  key: string;
  icon: ReactNode;
  label: string;
}> = [
  {
    group: 'overview',
    key: `${GROUP_KEY_PREFIX}overview`,
    icon: <LayoutDashboard />,
    label: '概览',
  },
  {
    group: 'system',
    key: `${GROUP_KEY_PREFIX}system`,
    icon: <Settings />,
    label: '系统管理',
  },
  {
    group: 'ops',
    key: `${GROUP_KEY_PREFIX}ops`,
    icon: <FileText />,
    label: '运维',
  },
  {
    group: 'plugin',
    key: `${GROUP_KEY_PREFIX}plugin`,
    icon: <Blocks />,
    label: '插件管理',
  },
];

/* ============================ 侧边栏菜单渲染 ============================ */

/** 单个菜单叶子项：墨蓝导航内以左侧标线和文字对比表达当前位置。 */
function NavLeaf({
  item,
  active,
  collapsed,
  onClick,
}: {
  item: MenuItemModel;
  active: boolean;
  collapsed: boolean;
  onClick: () => void;
}) {
  const content = (
    <button
      type="button"
      disabled={item.disabled}
      onClick={onClick}
      aria-current={active ? 'page' : undefined}
      className={cn(
        'dashboard-nav-item flex w-full cursor-pointer items-center gap-3 px-3 py-2.5 text-left text-[13px] transition-colors',
        'disabled:pointer-events-none disabled:opacity-50',
        collapsed && 'justify-center px-0',
        active
          ? 'bg-[var(--color-nav-active)] font-medium text-[color:var(--color-nav-text)]'
          : 'text-[color:var(--color-nav-muted)] hover:bg-[var(--color-nav-surface)] hover:text-[color:var(--color-nav-text)]',
      )}
    >
      {item.icon && (
        <span
          className={cn(
            'flex size-4 shrink-0 items-center justify-center [&_svg]:size-[17px]',
            active && 'text-[color:var(--color-nav-accent)]',
          )}
        >
          {item.icon}
        </span>
      )}
      {!collapsed && <span className="truncate">{item.label}</span>}
    </button>
  );

  if (collapsed) {
    return (
      <Tooltip>
        <TooltipTrigger asChild>{content}</TooltipTrigger>
        <TooltipContent side="right">{item.label}</TooltipContent>
      </Tooltip>
    );
  }
  return content;
}

/** 可折叠分组（组头 + 子项列表）；折叠侧边栏时组头只剩图标，点击展开侧边栏 */
function NavGroup({
  item,
  open,
  collapsed,
  activePath,
  onToggle,
  onLeafClick,
}: {
  item: MenuItemModel;
  open: boolean;
  collapsed: boolean;
  activePath: string;
  onToggle: () => void;
  onLeafClick: (item: MenuItemModel) => void;
}) {
  const groupActive = (item.children || []).some(
    (child) => child.key === activePath || (child.children || []).some((c) => c.key === activePath),
  );

  /**
   * 带页面路由的组头可跳转；/dashboard/group/ 下的目录只做展开/收起。
   * 插件管理使用目录节点，实际页面由同名二级菜单打开。
   */
  const isNavigateGroup =
    !!item.key && item.key.startsWith('/') && !item.key.startsWith(GROUP_KEY_PREFIX);
  const headerOnClick = () => {
    if (isNavigateGroup) onLeafClick(item);
    onToggle();
  };
  const header = (
    <button
      type="button"
      onClick={headerOnClick}
      aria-expanded={open}
      className={cn(
        'dashboard-nav-item flex w-full cursor-pointer items-center gap-3 px-3 py-2.5 text-left text-[13px] transition-colors',
        collapsed && 'justify-center px-0',
        groupActive
          ? 'font-medium text-[color:var(--color-nav-text)]'
          : 'text-[color:var(--color-nav-muted)] hover:bg-[var(--color-nav-surface)] hover:text-[color:var(--color-nav-text)]',
      )}
    >
      {item.icon && (
        <span className="flex size-4 shrink-0 items-center justify-center [&_svg]:size-4">
          {item.icon}
        </span>
      )}
      {!collapsed && (
        <>
          <span className="flex-1 truncate">{item.label}</span>
          <ChevronDown
            className={cn('size-3.5 shrink-0 transition-transform', open && 'rotate-180')}
          />
        </>
      )}
    </button>
  );

  return (
    <div>
      {collapsed ? (
        <Tooltip>
          <TooltipTrigger asChild>{header}</TooltipTrigger>
          <TooltipContent side="right">{item.label}</TooltipContent>
        </Tooltip>
      ) : (
        header
      )}
      {open && !collapsed && (
        <div className="mt-1 ml-2 space-y-0.5 border-l border-[color:var(--color-nav-border)] pl-2">
          {(item.children || []).map((child) =>
            child.key.startsWith(GROUP_KEY_PREFIX) ? null : (
              <NavLeaf
                key={child.key}
                item={child}
                active={child.key === activePath}
                collapsed={false}
                onClick={() => onLeafClick(child)}
              />
            ),
          )}
        </div>
      )}
    </div>
  );
}

/**
 * 仪表盘布局组件
 * 包含侧边栏菜单、顶部导航栏、标签页栏和内容区域
 */
export default function DashboardLayout({ children }: { children: React.ReactNode }) {
  /** 从认证上下文获取登录状态和用户信息 */
  const { isLogin, logout, loading, user } = useAuth();
  /** 明暗主题：切换后写入 localStorage 并同步到 <html data-theme> */
  const { mode: themeMode, toggle: toggleTheme } = useTheme();
  const router = useRouter();
  const pathname = usePathname();
  const [collapsed, setCollapsed] = useState(false);
  /** 菜单搜索关键词：有值时侧边栏从分组树切换为扁平匹配列表 */
  const [menuKeyword, setMenuKeyword] = useState('');
  /** 展开的分组 key 集合 */
  const [openGroupKeys, setOpenGroupKeys] = useState<Set<string>>(new Set());

  /** 视口是否处于移动端（≤768px）：驱动侧边栏抽屉模式与头部/内容区留白 */
  const [isMobile, setIsMobile] = useState(false);
  /** 移动端侧边栏抽屉是否展开 */
  const [mobileNavOpen, setMobileNavOpen] = useState(false);
  const mobileNavRef = useRef<HTMLElement>(null);

  // 移动导航是模态抽屉：焦点留在抽屉内，Esc 关闭，关闭后返回触发按钮。
  useEffect(() => {
    if (!isMobile || !mobileNavOpen) return;
    const drawer = mobileNavRef.current;
    if (!drawer) return;
    const previousFocus = document.activeElement;
    const rootOverflow = document.documentElement.style.overflow;
    document.documentElement.style.overflow = 'hidden';
    const focusable = () =>
      Array.from(
        drawer.querySelectorAll<HTMLElement>(
          'a[href], button:not([disabled]), input:not([disabled]), [tabindex="0"]',
        ),
      ).filter((element) => element.getClientRects().length > 0);
    focusable()[0]?.focus();
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        setMobileNavOpen(false);
        return;
      }
      if (event.key !== 'Tab') return;
      const elements = focusable();
      const first = elements[0];
      const last = elements[elements.length - 1];
      if (!first || !last) return;
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    };
    document.addEventListener('keydown', handleKeyDown);
    return () => {
      document.removeEventListener('keydown', handleKeyDown);
      document.documentElement.style.overflow = rootOverflow;
      if (previousFocus instanceof HTMLElement && previousFocus.isConnected) previousFocus.focus();
    };
  }, [isMobile, mobileNavOpen]);

  useEffect(() => {
    const mq = window.matchMedia('(max-width: 768px)');
    const apply = () => setIsMobile(mq.matches);
    apply();
    mq.addEventListener('change', apply);
    return () => mq.removeEventListener('change', apply);
  }, []);

  useEffect(() => {
    const mq = window.matchMedia('(min-width: 769px) and (max-width: 1024px)');
    const apply = () => {
      // 只在「进入平板带」时收拢一次，不劫持用户在带内的手动展开/收起
      if (mq.matches) setCollapsed(true);
    };
    apply();
    mq.addEventListener('change', apply);
    return () => mq.removeEventListener('change', apply);
  }, []);

  /** 侧边栏实际折叠态：移动端抽屉模式强制展开（需完整菜单文案） */
  const siderCollapsed = isMobile ? false : collapsed;
  const [openTabs, setOpenTabs] = useState<TabItem[]>([]);
  const [activeTab, setActiveTab] = useState(pathname);
  const [initialized, setInitialized] = useState(false);
  /** 顶栏全局搜索：输入即匹配菜单，回车进入第一个结果 */
  const [quickQuery, setQuickQuery] = useState('');
  // 记录上一次的 pathname，用于区分「路由真正跳转」与「openTabs 变化」，
  // 避免关闭页签后 setOpenTabs 触发 useEffect 把刚关闭的页签重新加回。
  const prevPathnameRef = useRef(pathname);
  const tabScrollRef = useRef<HTMLDivElement>(null);
  const activeTabRef = useRef<HTMLSpanElement>(null);

  // 必须 memo：下面 useMemo / effect 依赖 filteredMenuConfig，
  // 每次渲染新建数组会击穿下游 3 个 useMemo 和标签页初始化 effect。
  const userPermissions = useMemo(() => user?.permissions || [], [user?.permissions]);
  const filteredMenuConfig = useMemo(
    () => menuConfig.filter((item) => hasPermissionIn(userPermissions, item.permission)),
    [userPermissions],
  );

  /** 动态加载后端菜单配置 */
  const [backendMenuTree, setBackendMenuTree] = useState<SysMenu[] | null>(null);
  useEffect(() => {
    menuApi
      .getTree()
      .then((res) => {
        if (res.code === 200) setBackendMenuTree(res.data);
      })
      .catch(() => {});
  }, []);

  /** 全端统计 Web 端埋点：进入/路由变化上报 */
  useEffect(() => {
    initStatTracker();
  }, []);
  useEffect(() => {
    if (pathname) {
      trackPage(pathname);
    }
  }, [pathname]);

  const [pluginNavItems, setPluginNavItems] = useState<NavExtension[]>([]);
  useEffect(() => {
    getNavExtensions()
      .then((data) => {
        if (data) setPluginNavItems(data);
      })
      .catch(() => {});
  }, []);

  /**
   * 插件导航项按登录用户权限过滤（NavItem.permission）：
   * 插件页签的后端接口已声明权限，不过滤会出现「菜单可见、点进去全 403」。
   */
  const visiblePluginNavItems = useMemo(
    () =>
      pluginNavItems.filter(
        (n) =>
          hasPermissionIn(userPermissions, n.permission) ||
          // 推荐分析已并入轻听 API，只有分析权限的管理员也需要看到统一入口。
          (n.path === '/dashboard/qt' &&
            hasPermissionIn(userPermissions, QT_PERMISSIONS.recommendationView)),
      ),
    [pluginNavItems, userPermissions],
  );

  /** 构建侧边栏菜单和标签项，使用 useMemo 让数据就绪后自动重算并触发初始化补齐 */
  const { allTabItems, menuItems } = useMemo(() => {
    let allTabItems: TabItem[] = [];
    let menuItems: MenuItemModel[] = [];

    if (backendMenuTree && backendMenuTree.length > 0) {
      // 使用后端菜单配置
      const treeItems = buildMenuItemsFromTree(backendMenuTree, userPermissions);
      const flatItems = buildFlatTabItems(backendMenuTree, userPermissions);
      // 插件导航项按 NavItem.parentPath 挂载到宿主提供的目录。
      if (visiblePluginNavItems.length > 0) {
        attachPluginNav(treeItems, visiblePluginNavItems);
      }
      const pluginFlatItems: TabItem[] = visiblePluginNavItems.map((n) => ({
        key: n.path,
        icon: iconFor(n.path, n.icon, <Blocks />),
        label: n.label,
      }));
      allTabItems =
        flatItems.length > 0
          ? [...flatItems, ...pluginFlatItems]
          : [...filteredMenuConfig, ...pluginFlatItems];
      menuItems = treeItems;
    } else {
      // 使用硬编码配置（fallback）：按业务域分组，避免 14 项扁平一级列表难以定位
      const byGroup = (group: MenuGroup) =>
        filteredMenuConfig.filter((item) => item.group === group);
      const fallbackMenu: MenuItemModel[] = MENU_GROUPS.flatMap((meta) => {
        const items = byGroup(meta.group);
        if (items.length === 0) return [];
        return [
          {
            key: meta.key,
            icon: meta.icon,
            label: meta.label,
            children: items.map((item) => ({
              key: item.key,
              label: item.label,
              icon: item.icon,
            })),
          },
        ];
      });

      // 插件导航按 parentPath 挂载（fallback 模式同样生效；无父声明则顶层追加）
      if (visiblePluginNavItems.length > 0) {
        attachPluginNav(fallbackMenu, visiblePluginNavItems);
      }

      const fallbackFlat: TabItem[] = [
        ...filteredMenuConfig,
        ...visiblePluginNavItems.map((item) => ({
          key: item.path,
          icon: iconFor(item.path, item.icon, <Blocks />),
          label: item.label,
        })),
      ];
      allTabItems = fallbackFlat;
      menuItems = fallbackMenu;
    }

    allTabItems.push({ key: '/dashboard/profile', label: '个人中心', icon: <User /> });
    const seenPaths = new Set<string>();
    allTabItems = allTabItems.filter((item) => {
      if (seenPaths.has(item.key)) return false;
      seenPaths.add(item.key);
      return true;
    });
    return { allTabItems, menuItems };
  }, [backendMenuTree, filteredMenuConfig, visiblePluginNavItems, userPermissions]);

  const activeMenuPath = useMemo(
    () =>
      resolveNavigationPath(
        pathname,
        allTabItems.map((item) => item.key),
      ),
    [pathname, allTabItems],
  );

  /** 顶栏搜索匹配结果（按菜单名 / 路由匹配，最多取 8 条） */
  const quickResults = useMemo(() => {
    const q = quickQuery.trim().toLowerCase();
    if (!q) return [] as TabItem[];
    return allTabItems
      .filter((t) => t.label?.toLowerCase().includes(q) || t.key.toLowerCase().includes(q))
      .slice(0, 8);
  }, [quickQuery, allTabItems]);

  /**
   * 菜单搜索：菜单超过 10 项后逐项翻找成本高，输入关键词时把分组树扁平成
   * 命中的叶子项（分组本身不是路由，不作为可导航结果返回）
   */
  const displayedMenuItems = useMemo(() => {
    const keyword = menuKeyword.trim().toLowerCase();
    if (!keyword) return menuItems;
    const matches: MenuItemModel[] = [];
    const walk = (items: MenuItemModel[]) => {
      for (const item of items) {
        if (!item || item.disabled || !item.label) continue;
        if (item.children && item.children.length > 0) {
          walk(item.children);
        } else if (String(item.label).toLowerCase().includes(keyword)) {
          matches.push(item);
        }
      }
    };
    walk(menuItems);
    return matches;
  }, [menuItems, menuKeyword]);

  /** 面包屑：在菜单树中定位当前路径，生成「首页 → 分组 → 当前页」；
   *  仅两级及以上才渲染，单级页面（如仪表盘）与未登记路由不显示，保持克制 */
  const breadcrumbTrail = useMemo(() => {
    const trail: MenuItemModel[] = [];
    const walk = (items: MenuItemModel[]): boolean => {
      for (const item of items) {
        if (!item || item.disabled || !item.key) continue;
        trail.push(item);
        if (item.key === activeMenuPath) return true;
        if (item.children && walk(item.children)) return true;
        trail.pop();
      }
      return false;
    };
    walk(menuItems);
    return trail.length ? trail : allTabItems.filter((item) => item.key === activeMenuPath);
  }, [activeMenuPath, menuItems, allTabItems]);

  useEffect(() => {
    if (!loading && !isLogin) {
      router.push('/');
    }
  }, [isLogin, loading, router]);

  /** 页签过多时自动把当前页签滚动到可视区，避免新打开的页面被挤到视口外 */
  useEffect(() => {
    const scroller = tabScrollRef.current;
    const tab = activeTabRef.current;
    if (!scroller || !tab) return;

    const scrollerRect = scroller.getBoundingClientRect();
    const tabRect = tab.getBoundingClientRect();
    const edgeGap = 8;

    if (tabRect.left < scrollerRect.left + edgeGap) {
      scroller.scrollLeft += tabRect.left - scrollerRect.left - edgeGap;
    } else if (tabRect.right > scrollerRect.right - edgeGap) {
      scroller.scrollLeft += tabRect.right - scrollerRect.right + edgeGap;
    }
  }, [activeTab, openTabs]);

  /** 路由变化时自动管理标签页：新增或切换 */
  useEffect(() => {
    if (!initialized) {
      // 首次加载（含刷新）：只添加当前页签。
      // 若菜单/权限数据尚未就绪（currentTab 找不到），保持 initialized=false，
      // 待 allTabItems 变化（useMemo 依赖 backendMenuTree/pluginNavItems 等）后重跑本 effect 补初始化。
      const currentTab = allTabItems.find((item) => item.key === activeMenuPath);
      if (currentTab) {
        setOpenTabs([currentTab]);
        setActiveTab(currentTab.key);
        setInitialized(true);
      }
      prevPathnameRef.current = pathname;
      return;
    }
    // 仅当路由真正跳转（pathname 变化）时才新增页签。关闭页签触发 setOpenTabs 时
    // pathname 未变，prevPathnameRef 守卫阻止把刚关闭的页签重新加回（关闭竞态 bug）。
    if (prevPathnameRef.current !== pathname) {
      prevPathnameRef.current = pathname;
      const currentTab = allTabItems.find((item) => item.key === activeMenuPath);
      if (currentTab && !openTabs.find((tab) => tab.key === currentTab.key)) {
        setOpenTabs((prev) => [...prev, currentTab]);
      }
    }
    setActiveTab(activeMenuPath);
    // 依赖：pathname（路由跳转触发追加）、initialized（首次初始化）、
    // openTabs（关闭后重跑但被 prevPathname 守卫拦下）、allTabItems（菜单就绪后补初始化）。
  }, [pathname, activeMenuPath, initialized, openTabs, allTabItems]);

  /**
   * 当前路径命中的分组默认展开（递归，含「本身是路由」的分组）。
   *
   * 旧实现只认 `menu-group-*` 前缀的顶层分组。插件项按 parentPath 挂到
   * `/dashboard/plugin` 这类**本身就是路由**的分组下之后，旧判断永远不命中，
   * 进该页面时分组不展开，子项（文件存储）就看不见——必须去掉前缀限制。
   * 现在按菜单树递归收集所有「子项或孙项命中当前路径」的分组 key，
   * 同时把 key 等于当前路径的分组也算命中（点进父页面即展开其子项）。
   */
  useEffect(() => {
    if (siderCollapsed) return;
    const toOpen = new Set<string>();
    const walk = (items: MenuItemModel[], acc: Set<string>) => {
      for (const item of items) {
        if (!item.children || item.children.length === 0) continue;
        const childHit = item.children.some((c) => c.key === activeMenuPath);
        const grandHit = item.children.some((c) =>
          (c.children || []).some((g) => g.key === activeMenuPath),
        );
        if (childHit || grandHit || item.key === activeMenuPath) acc.add(item.key);
        walk(item.children, acc);
      }
    };
    walk(menuItems, toOpen);
    if (toOpen.size === 0) return;
    setOpenGroupKeys((prev) => {
      const next = new Set(prev);
      let changed = false;
      for (const k of toOpen) {
        if (!next.has(k)) {
          next.add(k);
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [activeMenuPath, menuItems, siderCollapsed]);

  /** 加载中显示全屏loading */
  if (loading) {
    return (
      <div
        style={{ height: '100dvh' }}
        className="flex items-center justify-center bg-[var(--color-bg-base)]"
      >
        <RotateCw className="text-muted-foreground size-8 animate-spin" />
      </div>
    );
  }

  /** 未登录时不渲染任何内容（由useEffect处理跳转） */
  if (!isLogin) return null;

  /** 菜单点击：导航到对应页面；分组节点由 NavGroup 处理展开；搜索命中后清空关键词 */
  const handleLeafClick = (item: MenuItemModel) => {
    if (item.key.startsWith(GROUP_KEY_PREFIX)) return;
    setMenuKeyword('');
    router.push(item.key);
    if (isMobile) setMobileNavOpen(false);
  };

  /** 分组展开/收起 */
  const toggleGroup = (key: string) => {
    setOpenGroupKeys((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  /** 标签页切换：导航到对应页面 */
  const handleTabChange = (key: string) => {
    router.push(key);
  };

  /** 标签页编辑（关闭）：移除标签并自动切换到相邻页或仪表盘 */
  const handleTabClose = (targetKey: string) => {
    // 首页仪表盘不可关闭；其他页签均可关闭（含当前页）
    if (targetKey === '/dashboard') return;
    const idx = openTabs.findIndex((tab) => tab.key === targetKey);
    const newTabs = openTabs.filter((tab) => tab.key !== targetKey);
    setOpenTabs(newTabs);
    // 若关闭的是当前激活页签，跳转到相邻页签（优先右侧）或仪表盘
    if (activeTab === targetKey) {
      if (newTabs.length > 0) {
        const next = newTabs[Math.min(idx, newTabs.length - 1)];
        router.push(next.key);
      } else {
        router.push('/dashboard');
      }
    }
  };

  /** 关闭其他标签页：只保留当前激活的标签 */
  const handleCloseOtherTabs = () => {
    const currentTab = openTabs.find((tab) => tab.key === activeTab);
    if (currentTab) {
      setOpenTabs([currentTab]);
    }
  };

  /** 关闭所有标签页：清空列表并跳转到仪表盘 */
  const handleCloseAllTabs = () => {
    setOpenTabs([]);
    router.push('/dashboard');
  };

  /** 关闭左侧标签页 */
  const handleCloseLeftTabs = () => {
    const idx = openTabs.findIndex((tab) => tab.key === activeTab);
    if (idx > 0) {
      setOpenTabs(openTabs.slice(idx));
    }
  };

  /** 关闭右侧标签页 */
  const handleCloseRightTabs = () => {
    const idx = openTabs.findIndex((tab) => tab.key === activeTab);
    if (idx >= 0 && idx < openTabs.length - 1) {
      setOpenTabs(openTabs.slice(0, idx + 1));
    }
  };

  /** 当前激活标签页索引 */
  const activeTabIndex = openTabs.findIndex((tab) => tab.key === activeTab);

  /** 标签页操作处理 */
  const handleTabAction = (actionKey: string) => {
    switch (actionKey) {
      case 'refresh':
        router.refresh();
        break;
      case 'closeCurrent':
        handleTabClose(activeTab);
        break;
      case 'closeOther':
        handleCloseOtherTabs();
        break;
      case 'closeLeft':
        handleCloseLeftTabs();
        break;
      case 'closeRight':
        handleCloseRightTabs();
        break;
      case 'closeAll':
        handleCloseAllTabs();
        break;
    }
  };

  /** 用户登出处理 */
  const handleLogout = async () => {
    await logout();
    router.push('/');
  };

  /** 面包屑渲染数据（分组节点不是路由，不做可点击项） */
  const breadcrumbAncestors = breadcrumbTrail
    .slice(0, -1)
    .filter((item) => !String(item.key).startsWith(GROUP_KEY_PREFIX));
  const breadcrumbLast = breadcrumbTrail[breadcrumbTrail.length - 1];
  const showBreadcrumb = !isMobile && breadcrumbTrail.length > 1;

  return (
    <div className="dashboard-shell">
      {/* 跳转正文：键盘用户不必逐个 Tab 穿过整条侧边栏与顶部菜单 */}
      <a
        href="#main-content"
        className="focus:border-border focus:bg-card focus:text-foreground sr-only focus:not-sr-only focus:fixed focus:top-4 focus:left-4 focus:z-[300] focus:rounded-md focus:border focus:px-3 focus:py-2 focus:text-sm focus:shadow-md"
      >
        跳到正文
      </a>
      {isMobile && mobileNavOpen && (
        // 遮罩只负责「点一下关掉抽屉」，对读屏无意义：用 aria-hidden 从无障碍树移除，
        // 关闭动作由抽屉自身的关闭按钮与 Esc 承担
        <div
          className="nav-mask fixed inset-0 z-30 bg-black/40"
          onClick={() => setMobileNavOpen(false)}
          aria-hidden="true"
        />
      )}

      {/* ==================== 侧边栏 ==================== */}
      <aside
        ref={mobileNavRef}
        id="dashboard-navigation"
        role={isMobile && mobileNavOpen ? 'dialog' : undefined}
        aria-label="工作区导航"
        aria-modal={isMobile && mobileNavOpen ? true : undefined}
        aria-hidden={isMobile && !mobileNavOpen ? true : undefined}
        inert={isMobile && !mobileNavOpen}
        className={cn(
          'dashboard-sider flex flex-col bg-[var(--color-nav-bg)]',
          // 阴影只在抽屉展开时出现；收起时 translateX(-100%) 的抽屉若仍带阴影，会在视口左缘漏出一条灰边
          isMobile && mobileNavOpen ? 'drawer-open' : '',
        )}
        style={{
          width: siderCollapsed ? 76 : 248,
          position: 'fixed',
          left: 0,
          top: 0,
          bottom: 0,
          zIndex: isMobile ? (mobileNavOpen ? 40 : -1) : 30,
          transform: isMobile ? (mobileNavOpen ? 'translateX(0)' : 'translateX(-100%)') : undefined,
          transition: isMobile ? 'transform 0.24s ease' : undefined,
        }}
      >
        {/* 品牌区 */}
        <div
          className={cn(
            'sider-logo flex h-16 shrink-0 items-center px-5',
            siderCollapsed && 'justify-center px-0',
            isMobile && 'justify-between',
          )}
        >
          {siderCollapsed ? <BrandMark /> : <BrandLockup inverted subtitle="应用与运维管理" />}
          {isMobile && (
            <button
              type="button"
              onClick={() => setMobileNavOpen(false)}
              className="flex size-[44px] shrink-0 cursor-pointer items-center justify-center rounded-lg text-[color:var(--color-nav-muted)] hover:bg-[var(--color-nav-surface)] hover:text-[color:var(--color-nav-text)]"
              aria-label="关闭导航菜单"
            >
              <X className="size-4" />
            </button>
          )}
        </div>

        {/* 搜索 + 菜单 */}
        <div className="sider-menu-wrap flex-1 overflow-x-hidden overflow-y-auto pb-4">
          {!siderCollapsed && (
            <div className="relative mx-3 mt-3 mb-1">
              <Search className="pointer-events-none absolute top-1/2 left-2.5 size-3.5 -translate-y-1/2 text-[color:var(--color-nav-muted)]" />
              <Input
                className="sider-search h-9 border-[color:var(--color-nav-border)] bg-[var(--color-nav-surface)] pl-8 text-xs text-[color:var(--color-nav-text)] shadow-none placeholder:text-[color:var(--color-nav-muted)] hover:border-[color:var(--color-nav-muted)] focus-visible:border-[color:var(--color-nav-accent)]"
                placeholder="搜索菜单"
                value={menuKeyword}
                onChange={(e) => setMenuKeyword(e.target.value)}
                aria-label="搜索菜单"
              />
            </div>
          )}
          {menuKeyword.trim() && displayedMenuItems.length === 0 && !siderCollapsed ? (
            <div className="sider-search-empty flex flex-col items-center gap-1.5 px-4 py-6 text-xs text-[color:var(--color-nav-muted)]">
              <Inbox className="size-5" strokeWidth={1.5} aria-hidden />
              <span>未找到匹配的菜单</span>
            </div>
          ) : (
            <nav className="mt-3 space-y-0.5 px-3">
              {displayedMenuItems.map((item) =>
                (item.children && item.children.length > 0) ||
                item.key.startsWith(GROUP_KEY_PREFIX) ? (
                  <NavGroup
                    key={item.key}
                    item={item}
                    open={openGroupKeys.has(item.key)}
                    collapsed={siderCollapsed}
                    activePath={activeMenuPath}
                    onToggle={() => {
                      if (siderCollapsed) {
                        // 折叠态点击分组图标 = 展开侧边栏
                        setCollapsed(false);
                        setOpenGroupKeys((prev) => new Set(prev).add(item.key));
                      } else {
                        toggleGroup(item.key);
                      }
                    }}
                    onLeafClick={handleLeafClick}
                  />
                ) : (
                  <NavLeaf
                    key={item.key}
                    item={item}
                    active={item.key === activeMenuPath}
                    collapsed={siderCollapsed}
                    onClick={() => handleLeafClick(item)}
                  />
                ),
              )}
            </nav>
          )}
        </div>

        {!isMobile && (
          <div className="shrink-0 border-t border-[color:var(--color-nav-border)] p-3">
            <button
              type="button"
              onClick={() => setCollapsed(!siderCollapsed)}
              className="flex h-10 w-full cursor-pointer items-center gap-3 rounded-lg px-3 text-xs text-[color:var(--color-nav-muted)] transition-colors hover:bg-[var(--color-nav-surface)] hover:text-[color:var(--color-nav-text)]"
              aria-label={siderCollapsed ? '展开侧边栏' : '收起侧边栏'}
              title={siderCollapsed ? '展开侧边栏' : '收起侧边栏'}
            >
              <span className={cn('flex shrink-0', siderCollapsed && 'w-full justify-center')}>
                {siderCollapsed ? (
                  <PanelLeftOpen className="size-4" />
                ) : (
                  <PanelLeftClose className="size-4" />
                )}
              </span>
              {!siderCollapsed && <span>收起导航</span>}
            </button>
          </div>
        )}
      </aside>
      {/* ==================== 主区 ==================== */}
      <div
        className="dashboard-main"
        inert={isMobile && mobileNavOpen}
        style={{
          marginLeft: isMobile ? 0 : siderCollapsed ? 76 : 248,
          transition: 'margin-left 0.2s',
        }}
      >
        {/* 头部 */}
        <header className="dashboard-header safe-top flex items-center gap-3 px-4">
          {isMobile && (
            <button
              type="button"
              onClick={() => setMobileNavOpen(true)}
              className="text-muted-foreground hover:bg-muted hover:text-foreground flex size-[44px] shrink-0 cursor-pointer items-center justify-center rounded-lg border border-[color:var(--color-border)]"
              aria-label="打开导航菜单"
              aria-expanded={mobileNavOpen}
              aria-controls="dashboard-navigation"
            >
              <Menu className="size-5" />
            </button>
          )}
          {!showBreadcrumb && (
            <div className="text-foreground min-w-0 flex-1 truncate text-sm font-semibold">
              {breadcrumbLast?.label || '工作台'}
            </div>
          )}
          {/* 面包屑：左侧（flex-1 占满剩余空间，把右侧操作区顶到最右） */}
          {showBreadcrumb && (
            <Breadcrumb className="min-w-0 flex-1">
              <BreadcrumbList>
                <BreadcrumbItem>
                  <a
                    onClick={() => router.push('/dashboard')}
                    className="hover:text-foreground cursor-pointer"
                  >
                    首页
                  </a>
                </BreadcrumbItem>
                {breadcrumbAncestors.map((item) => (
                  <Fragment key={item.key}>
                    <BreadcrumbSeparator />
                    <BreadcrumbItem>
                      <a
                        onClick={() => router.push(item.key)}
                        className="hover:text-foreground cursor-pointer"
                      >
                        {item.label}
                      </a>
                    </BreadcrumbItem>
                  </Fragment>
                ))}
                <BreadcrumbSeparator />
                <BreadcrumbItem>
                  <BreadcrumbPage>{breadcrumbLast.label}</BreadcrumbPage>
                </BreadcrumbItem>
              </BreadcrumbList>
            </Breadcrumb>
          )}

          {/* 顶栏全局搜索：输入即匹配菜单，回车进入第一个结果。 */}
          {!isMobile && (
            <div className="relative ml-3 w-[248px] shrink-0">
              <Search className="pointer-events-none absolute top-1/2 left-3 z-10 size-3.5 -translate-y-1/2 text-[color:var(--color-text-tertiary)]" />
              <Input
                value={quickQuery}
                onChange={(e) => setQuickQuery(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' && quickResults[0]) {
                    router.push(quickResults[0].key);
                    setQuickQuery('');
                  }
                  if (e.key === 'Escape') setQuickQuery('');
                }}
                placeholder="搜索页面 / 功能"
                aria-label="搜索页面"
                className="bg-card hover:border-input h-9 border-[color:var(--color-border)] pl-9 text-[13px] shadow-none"
              />
              {quickQuery.trim() && (
                <div className="bg-popover absolute top-11 left-0 z-30 w-full overflow-hidden rounded-xl border border-[color:var(--color-border)] p-1.5 shadow-[var(--shadow-lg)]">
                  {quickResults.length === 0 ? (
                    <div className="px-3 py-2 text-xs text-[color:var(--color-text-tertiary)]">
                      没有匹配的页面
                    </div>
                  ) : (
                    quickResults.map((item) => (
                      <button
                        key={item.key}
                        type="button"
                        onClick={() => {
                          router.push(item.key);
                          setQuickQuery('');
                        }}
                        className="flex w-full cursor-pointer items-center gap-2 rounded-md px-3 py-2 text-left text-[13px] transition-colors hover:bg-[var(--color-bg-tint)]"
                      >
                        <span className="flex size-4 items-center text-[color:var(--color-text-tertiary)] [&_svg]:size-4">
                          {item.icon}
                        </span>
                        <span className="truncate">{item.label}</span>
                      </button>
                    ))
                  )}
                </div>
              )}
            </div>
          )}

          {/* 右侧操作区：主题 / 通知 / 当前账号；侧栏收缩入口位于导航底部。 */}
          <div className={cn('flex items-center gap-1.5', showBreadcrumb ? '' : 'ml-auto')}>
            <Button
              variant="ghost"
              size="icon"
              onClick={toggleTheme}
              title={themeMode === 'dark' ? '切换到浅色模式' : '切换到深色模式'}
              aria-label={themeMode === 'dark' ? '切换到浅色模式' : '切换到深色模式'}
            >
              {themeMode === 'dark' ? <Sun /> : <Moon />}
            </Button>
            <NoticeBell />

            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <button
                  type="button"
                  aria-label={isMobile ? '账号菜单' : undefined}
                  className="header-user focus-visible:ring-ring/50 flex cursor-pointer items-center gap-2 rounded-md outline-none focus-visible:ring-[3px]"
                >
                  <span
                    aria-hidden="true"
                    className="bg-foreground text-background flex size-8 items-center justify-center rounded-full text-[13px] font-semibold"
                  >
                    {(user?.username || 'A').charAt(0).toUpperCase()}
                  </span>
                  <span className={cn('flex flex-col gap-0.5 leading-tight', isMobile && 'hidden')}>
                    <span className="username-text text-foreground text-xs font-medium">
                      {user?.username || '管理员'}
                    </span>
                    {user && user.roles.length > 0 && (
                      <span className="text-muted-foreground text-[10px]">
                        {user.roles.join('、')}
                      </span>
                    )}
                  </span>
                </button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" className="min-w-36">
                <DropdownMenuItem onClick={() => router.push('/dashboard/profile')}>
                  <User />
                  个人中心
                </DropdownMenuItem>
                <DropdownMenuItem variant="destructive" onClick={handleLogout}>
                  <LogOut />
                  退出登录
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          </div>
        </header>

        {/* 页签条 */}
        {openTabs.length > 0 && (
          <div className="tabs-wrapper sticky z-10 flex items-center overflow-hidden border-b border-[color:var(--color-border)] px-3 sm:px-[26px]">
            <div
              ref={tabScrollRef}
              className="flex min-w-0 flex-1 [scrollbar-width:none] overflow-x-auto scroll-smooth [&::-webkit-scrollbar]:hidden"
            >
              <div className="flex whitespace-nowrap">
                {openTabs.map((tab) => {
                  const active = tab.key === activeTab;
                  const closable = tab.key !== '/dashboard';
                  return (
                    <span
                      key={tab.key}
                      ref={active ? activeTabRef : undefined}
                      role="tab"
                      aria-selected={active}
                      tabIndex={0}
                      onClick={() => handleTabChange(tab.key)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter' || e.key === ' ') handleTabChange(tab.key);
                      }}
                      className={cn(
                        'dashboard-tab group relative inline-flex cursor-pointer items-center gap-2 border-b-2 px-3.5 py-3 text-[12.5px] transition-colors',
                        active
                          ? 'border-[color:var(--color-brand)] font-medium text-[color:var(--color-brand-text)]'
                          : 'border-transparent text-[color:var(--color-text-tertiary)] hover:bg-[var(--color-bg-tint)] hover:text-[color:var(--color-text)]',
                      )}
                    >
                      <span className="flex size-4 items-center [&_svg]:size-4">{tab.icon}</span>
                      <span>{tab.label}</span>
                      {closable && (
                        <button
                          type="button"
                          aria-label={`关闭 ${tab.label}`}
                          onClick={(e) => {
                            e.stopPropagation();
                            handleTabClose(tab.key);
                          }}
                          className="hover:bg-accent ml-0.5 cursor-pointer rounded-sm p-0.5 opacity-50 transition-opacity group-hover:opacity-100 focus:opacity-100"
                        >
                          <X className="size-3.5" />
                        </button>
                      )}
                    </span>
                  );
                })}
              </div>
            </div>
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button
                  variant="ghost"
                  size="icon"
                  className="ml-2 shrink-0"
                  title="标签操作"
                  aria-label="标签操作"
                >
                  <MoreHorizontal />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" className="min-w-32">
                <DropdownMenuItem onClick={() => handleTabAction('refresh')}>
                  <RotateCw />
                  刷新当前
                </DropdownMenuItem>
                <DropdownMenuSeparator />
                <DropdownMenuItem
                  disabled={openTabs.length <= 1}
                  onClick={() => handleTabAction('closeCurrent')}
                >
                  <X />
                  关闭当前
                </DropdownMenuItem>
                <DropdownMenuItem
                  disabled={openTabs.length <= 1}
                  onClick={() => handleTabAction('closeOther')}
                >
                  <X />
                  关闭其他
                </DropdownMenuItem>
                <DropdownMenuItem
                  disabled={activeTabIndex <= 0}
                  onClick={() => handleTabAction('closeLeft')}
                >
                  <X />
                  关闭左侧
                </DropdownMenuItem>
                <DropdownMenuItem
                  disabled={activeTabIndex >= openTabs.length - 1 || activeTabIndex < 0}
                  onClick={() => handleTabAction('closeRight')}
                >
                  <X />
                  关闭右侧
                </DropdownMenuItem>
                <DropdownMenuSeparator />
                <DropdownMenuItem variant="destructive" onClick={() => handleTabAction('closeAll')}>
                  <XCircle />
                  关闭全部
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          </div>
        )}

        {/* 内容区 */}
        <main
          id="main-content"
          tabIndex={-1}
          className="dashboard-content fade-in p-4 outline-none"
        >
          {children}
        </main>
      </div>
    </div>
  );
}
