import React, { useState } from 'react';
import { createRoot } from 'react-dom/client';
import { Select as CompatSelect, TreeSelect } from '@/components/antd-compat/Inputs';
import {
  Select,
  SelectTrigger,
  SelectValue,
  SelectContent,
  SelectItem,
} from '@/components/ui/select';
import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';
import { Dialog, DialogContent, DialogTitle } from '@/components/ui/dialog';
import DictPage from '@/app/dashboard/system/dict/page';
import client from '@/api/client';

const options = [
  { value: 'qq', label: 'QQ音乐' },
  {
    value: 'migu',
    label: (
      <span>
        咪咕<b>音乐</b>
      </span>
    ),
  },
  { value: 'qs', label: '汽水音乐' },
  { value: 'off', label: '停用平台', disabled: true },
];
client.defaults.adapter = async (config) => ({
  config,
  status: 200,
  statusText: 'OK',
  headers: {},
  data: {
    code: 200,
    msg: 'OK',
    timestamp: 1,
    data: config.url?.endsWith('/type/all')
      ? [
          { id: 1, dictName: '推荐音源平台', dictCode: 'qt_rec_platform', status: 1 },
          { id: 2, dictName: '推荐曲风', dictCode: 'qt_rec_label', status: 1 },
        ]
      : config.url?.endsWith('/data/page')
        ? {
            current: 1,
            size: 10,
            total: 1,
            records: [{ id: 7, dictTypeId: 1, dictLabel: '汽水音乐', dictValue: 'qs', status: 1 }],
          }
        : config.url?.endsWith('/data/byCode')
          ? [
              {
                id: 20,
                dictValue: '1',
                dictLabel: config.params?.code === 'qt_yes_no' ? '是' : '启用',
                status: 1,
              },
              {
                id: 21,
                dictValue: '0',
                dictLabel: config.params?.code === 'qt_yes_no' ? '否' : '停用',
                status: 1,
              },
            ]
          : [],
  },
});
function Fixture() {
  const [single, setSingle] = useState<string | null>('qq');
  const [multi, setMulti] = useState(['qq']);
  const [tags, setTags] = useState(['first']);
  const [remote, setRemote] = useState('');
  const [tree, setTree] = useState<string[]>([]);
  const [value, setValue] = useState('qq');
  const [suffix, setSuffix] = useState('');
  const [nativeValue, setNativeValue] = useState('');
  const [formValue, setFormValue] = useState('');
  const [dialog, setDialog] = useState(false);
  const [asyncPlatforms, setAsyncPlatforms] = useState<string[]>([]);
  const compound = (label: string, longList = false) => (
    <Select value={value} onValueChange={setValue}>
      <SelectTrigger aria-label={label}>
        <SelectValue placeholder="选择音源" />
      </SelectTrigger>
      <SelectContent>
        {options.map((option) => (
          <SelectItem key={option.value} value={option.value} disabled={option.disabled}>
            {option.label}
            {suffix}
          </SelectItem>
        ))}
        {longList &&
          Array.from({ length: 40 }, (_, index) => (
            <SelectItem key={index} value={`extra-${index}`}>
              附加音源 {index}
            </SelectItem>
          ))}
      </SelectContent>
    </Select>
  );
  return (
    <main style={{ padding: 24, maxWidth: 700, display: 'grid', gap: 20 }}>
      <h1>下拉搜索回归夹具</h1>
      <section id="single">
        <h2>通用单选</h2>
        <CompatSelect
          aria-label="通用单选"
          allowClear
          value={single}
          onChange={(next) => setSingle(next ?? null)}
          options={options}
        />
        <output>{JSON.stringify(single)}</output>
      </section>
      <section id="multi">
        <h2>多选</h2>
        <CompatSelect
          aria-label="多选"
          mode="multiple"
          value={multi}
          onChange={setMulti}
          options={options}
        />
        <output>{JSON.stringify(multi)}</output>
      </section>
      <section id="tags">
        <h2>自由标签</h2>
        <CompatSelect
          aria-label="自由标签"
          mode="tags"
          value={tags}
          onChange={setTags}
          options={options}
        />
        <output>{JSON.stringify(tags)}</output>
      </section>
      <section id="remote">
        <h2>远程搜索</h2>
        <CompatSelect
          aria-label="远程搜索"
          options={options}
          filterOption={false}
          onSearch={setRemote}
        />
        <output>{remote}</output>
      </section>
      <section id="tree">
        <h2>树形选择</h2>
        <TreeSelect
          placeholder="选择树形平台"
          treeCheckable
          value={tree}
          onChange={setTree}
          treeData={[
            {
              title: '平台',
              value: 'root',
              children: [
                { title: 'QQ音乐', value: 'qq' },
                { title: '汽水音乐', value: 'qs' },
              ],
            },
          ]}
        />
        <output>{JSON.stringify(tree)}</output>
      </section>
      <section id="compound">
        <h2>组合选择框</h2>
        {compound('组合选择框')}
        <output>{value}</output>
        <button type="button" onClick={() => setSuffix('（更新）')}>
          更新标签
        </button>
      </section>
      <section id="native">
        <h2>原生表单适配</h2>
        <form onSubmit={(event) => event.preventDefault()}>
          <label htmlFor="native-platform">表单平台</label>
          <SearchableNativeSelect
            id="native-platform"
            name="platform"
            aria-label="表单平台"
            value={nativeValue}
            onChange={(event) => setNativeValue(event.target.value)}
          >
            <option value="">全部平台</option>
            <option value="0">零值</option>
            <optgroup label="音源">
              {options.map((option) => (
                <option key={option.value} value={option.value} disabled={option.disabled}>
                  {typeof option.label === 'string' ? option.label : '咪咕音乐'}
                </option>
              ))}
            </optgroup>
          </SearchableNativeSelect>
          <button
            type="button"
            onClick={(event) =>
              setFormValue(String(new FormData(event.currentTarget.form!).get('platform')))
            }
          >
            读取表单
          </button>
          <output>{JSON.stringify({ nativeValue, formValue })}</output>
        </form>
      </section>
      <section id="disabled">
        <h2>禁用</h2>
        <CompatSelect aria-label="禁用选择" disabled value="qq" options={options} />
      </section>
      <section id="resets">
        <h2>表单重置</h2>
        <form>
          <SearchableNativeSelect aria-label="原生重置音源" name="native" defaultValue="qq">
            <option value="qq">QQ音乐</option>
            <option value="qs">汽水音乐</option>
          </SearchableNativeSelect>
          <Select name="compound" defaultValue="qq">
            <SelectTrigger aria-label="组合重置音源">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value="qq">QQ音乐</SelectItem>
              <SelectItem value="qs">汽水音乐</SelectItem>
            </SelectContent>
          </Select>
          <button type="reset">重置表单音源</button>
        </form>
      </section>
      <section id="async-options">
        <h2>异步选项</h2>
        <SearchableNativeSelect aria-label="异步音源">
          {asyncPlatforms.map((platform) => (
            <option key={platform} value={platform}>
              {platform}
            </option>
          ))}
        </SearchableNativeSelect>
        <button type="button" onClick={() => setAsyncPlatforms(['qq', 'qs'])}>
          加载音源
        </button>
        <button type="button" onClick={() => setAsyncPlatforms(['qs'])}>
          移除首个音源
        </button>
      </section>
      <label>
        <span>嵌套标签音源</span>
        <SearchableNativeSelect defaultValue="qq">
          <option value="qq">QQ音乐</option>
          <option value="qs">汽水音乐</option>
        </SearchableNativeSelect>
      </label>
      <button type="button" onClick={() => setDialog(true)}>
        打开测试弹窗
      </button>
      <Dialog open={dialog} onOpenChange={setDialog}>
        <DialogContent>
          <DialogTitle>弹窗内选择</DialogTitle>
          {compound('弹窗音源', true)}
          <p>选择值：{value}</p>
        </DialogContent>
      </Dialog>
    </main>
  );
}
createRoot(document.getElementById('root')!).render(
  <React.StrictMode>{location.pathname === '/dict' ? <DictPage /> : <Fixture />}</React.StrictMode>,
);
