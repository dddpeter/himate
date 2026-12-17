import { useEffect } from 'react'
import { createPortal } from 'react-dom'
import { Icon } from './Sidebar'
import './Lightbox.scss';

/** 全屏灯箱预览：点遮罩 / ESC / 关闭按钮收起。 */
export default function Lightbox({ src, alt, onClose }: { src: string; alt?: string; onClose: () => void }) {
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    document.addEventListener('keydown', onKey)
    document.body.style.overflow = 'hidden'
    return () => {
      document.removeEventListener('keydown', onKey)
      document.body.style.overflow = ''
    }
  }, [onClose])

  return createPortal(
    <div
      className="lightbox"
      role="dialog"
      aria-modal="true"
      aria-label={alt || '图片预览'}
      onClick={onClose}
    >
      <button type="button" className="lightbox__close" aria-label="关闭预览" onClick={onClose}>
        <Icon.X />
      </button>
      <img
        className="lightbox__img"
        src={src}
        alt={alt || ''}
        onClick={(e) => e.stopPropagation()}
      />
    </div>,
    document.body,
  )
}
